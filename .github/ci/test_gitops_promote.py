"""배포 PR을 병합하지 않은 상태의 누적 갱신과 실패 경계를 검증한다."""
import copy
import base64
import ast
import json
import os
import re
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

try:
    import gitops_promote as promotion
except ModuleNotFoundError:
    promotion = None

A, B, C, D = (letter * 40 for letter in 'abcd')
P1, P2 = '1' * 32, '2' * 32
DIGEST = 'sha256:' + '1' * 64
REGISTRY = '642323425230.dkr.ecr.ap-northeast-2.amazonaws.com'
BASE = '''# 운영 환경 주석을 보존한다.
config:
  MYSQL_HOST: "original-db"
apps:
  spring-boot:
    image: { tag: "sha-aaaaaaa" }
  frontend:
    image: { tag: "sha-aaaaaaa" } # 프론트
  llm-gateway:
    image: { tag: "sha-aaaaaaa" }
  prescription-api:
    image: { tag: "sha-aaaaaaa" }
  certificate-api:
    image: { tag: "sha-aaaaaaa" }
  validation-agent:
    image: { tag: "sha-aaaaaaa" }
  xraygraph:
    image: { tag: "sha-aaaaaaa" }
  flask-radiology:
    image: { tag: "sha-aaaaaaa" }
seed:
  data:
    image: { tag: "sha-aaaaaaa" }
'''


def edit(text, app, old, new):
    return text.replace(f'  {app}:\n    image: {{ tag: "{old}" }}',
                        f'  {app}:\n    image: {{ tag: "{new}" }}')


class LinearHistory:
    """외부 EMR git 저장소 대신 명시한 A → B → C → D 이력을 제공한다."""
    commits = [A, B, C, D]

    def resolve(self, value):
        matches = [sha for sha in self.commits if sha.startswith(value)]
        if len(matches) != 1:
            raise ValueError('알 수 없거나 모호한 커밋')
        return matches[0]

    def ancestor(self, older, newer):
        return self.commits.index(self.resolve(older)) <= self.commits.index(self.resolve(newer))


def snapshot(**overrides):
    data = dict(base_sha='1' * 40, base_tree='2' * 40, base_values=BASE,
                head_sha=None, head_values=None, ancestor_values=None,
                head_source=None, head_proposal_id=P1, merged_values=None, pr=None)
    data.update(overrides)
    return data


def receipt(service='frontend', sha=B, run='42', **overrides):
    data = dict(schema=1, repository='HappyGladDelightedJoy/bitcomputer-emr',
                source_sha=sha, run_id=run, service=service,
                image=f'{REGISTRY}/emr/{service}:sha-{sha[:7]}', digest=DIGEST)
    data.update(overrides)
    return data


class PromotionTests(unittest.TestCase):
    def test_unregistered_service_image_tag_is_not_silently_ignored(self):
        values = BASE.replace('apps:\n', 'apps:\n  new-service:\n    image: { tag: "sha-aaaaaaa" }\n', 1)
        with self.assertRaisesRegex(ValueError, '등록'):
            promotion.read_tags(values)

    def setUp(self):
        self.assertIsNotNone(promotion, 'GitOps 배포 PR 갱신 기능이 아직 구현되지 않았습니다.')
        self.history = LinearHistory()

    def plan(self, state=None, services=('frontend',), sha=B):
        records = {name: receipt(name, sha) for name in services}
        return promotion.plan_update(state or snapshot(), records, sha, self.history)

    def pending(self, values, sha=B, **overrides):
        return snapshot(head_sha='3' * 40, head_values=values, ancestor_values=BASE,
                        head_source=sha,
                        pr=dict(number=7, state='open', merged_at=None, body='', html_url='https://example.test/7'),
                        **overrides)

    def test_new_release_changes_only_the_requested_image_tag(self):
        result = self.plan()
        self.assertEqual(result['values'], edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb'))
        self.assertEqual(result['changed'], {'frontend': ('sha-aaaaaaa', 'sha-bbbbbbb')})

    def test_unmerged_frontend_is_preserved_when_next_run_changes_backend(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        result = self.plan(self.pending(pending), ('spring-boot',), C)
        expected = edit(pending, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc')
        self.assertEqual(result['values'], expected)
        self.assertEqual(set(result['changed']), {'frontend', 'spring-boot'})

    def test_newer_same_service_supersedes_its_pending_tag(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        self.assertIn('"sha-ccccccc"', self.plan(self.pending(pending), sha=C)['values'])

    def test_old_run_never_replaces_a_newer_pending_tag(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-ccccccc')
        result = self.plan(self.pending(pending, C), sha=B)
        self.assertEqual(result['values'], pending)
        self.assertEqual(result['source_sha'], C)

    def test_same_run_can_resume_without_duplicating_or_reverting_changes(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        result = self.plan(self.pending(pending))
        self.assertEqual(result['values'], pending)

    def test_prescription_updates_both_api_deployments(self):
        result = self.plan(services=('prescription',))
        expected = edit(edit(BASE, 'prescription-api', 'sha-aaaaaaa', 'sha-bbbbbbb'),
                        'certificate-api', 'sha-aaaaaaa', 'sha-bbbbbbb')
        self.assertEqual(result['values'], expected)

    def test_seeder_updates_seed_data_instead_of_creating_an_app(self):
        result = self.plan(services=('seeder',))
        self.assertEqual(result['values'], BASE.replace('seed:\n  data:\n    image: { tag: "sha-aaaaaaa" }',
                                                       'seed:\n  data:\n    image: { tag: "sha-bbbbbbb" }'))

    def test_latest_main_configuration_is_preserved_while_rebasing_pending_tags(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        state = self.pending(pending, base_values=BASE.replace('original-db', 'new-db'))
        result = self.plan(state, ('spring-boot',), C)
        self.assertIn('MYSQL_HOST: "new-db"', result['values'])
        self.assertIn('"sha-bbbbbbb" } # 프론트', result['values'])

    def test_manual_non_image_change_in_pending_branch_stops_instead_of_discarding_it(self):
        state = self.pending(BASE.replace('original-db', 'human-db'))
        with self.assertRaisesRegex(ValueError, '이미지 태그 외'):
            self.plan(state)

    def test_same_field_changed_in_main_and_pending_requires_human_resolution(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        latest = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-ccccccc')
        with self.assertRaisesRegex(ValueError, '동시에 변경'):
            self.plan(self.pending(pending, base_values=latest), sha=D)

    def test_closed_unmerged_pr_is_not_recreated_by_the_same_or_older_run(self):
        state = self.pending(edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-ccccccc'), C)
        state['pr']['state'] = 'closed'
        self.assertEqual(self.plan(state, sha=B)['status'], 'rejected')
        self.assertEqual(self.plan(state, sha=C)['status'], 'rejected')

    def test_new_commit_after_rejection_does_not_carry_rejected_other_service(self):
        state = self.pending(edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb'))
        state['pr']['state'] = 'closed'
        result = self.plan(state, ('spring-boot',), C)
        self.assertEqual(result['values'], edit(BASE, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc'))

    def test_retry_after_merged_pr_does_not_open_a_duplicate(self):
        merged = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        state = self.pending(merged, base_values=merged)
        state['pr'].update(state='closed', merged_at='2026-09-07T12:00:00Z')
        self.assertEqual(self.plan(state)['status'], 'noop')

    def test_old_run_never_rolls_back_an_already_merged_image(self):
        state = snapshot(base_values=edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-ccccccc'))
        self.assertEqual(self.plan(state, sha=B)['status'], 'noop')

    def test_branch_created_before_a_failed_pr_creation_is_recovered(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        state = self.pending(pending)
        state['pr'] = None
        self.assertEqual(self.plan(state, ('spring-boot',), C)['values'],
                         edit(pending, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc'))

    def test_inconsistent_shared_image_tags_are_rejected(self):
        with self.assertRaisesRegex(ValueError, '공유 이미지'):
            self.plan(snapshot(base_values=edit(BASE, 'certificate-api', 'sha-aaaaaaa', 'sha-bbbbbbb')))

    def test_duplicate_yaml_keys_are_rejected(self):
        with self.assertRaisesRegex(ValueError, '중복'):
            self.plan(snapshot(base_values=BASE + 'apps: {}\n'))

    def test_unknown_sha_tag_stops_instead_of_assuming_it_is_old(self):
        with self.assertRaises(ValueError):
            self.plan(snapshot(base_values=edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-eeeeeee')))

    def test_unrelated_history_cannot_be_promoted(self):
        class Diverged(LinearHistory):
            def ancestor(self, older, newer):
                return older == newer
        with self.assertRaisesRegex(ValueError, '분기'):
            promotion.plan_update(snapshot(), {'frontend': receipt()}, B, Diverged())

    def test_complete_publication_receipts_are_accepted(self):
        records = promotion.validate_receipts([receipt()], ['frontend'], B, '42', REGISTRY)
        self.assertEqual(records['frontend']['digest'], DIGEST)

    def test_partial_publication_never_promotes_even_one_image(self):
        with self.assertRaisesRegex(ValueError, '게시 증거'):
            promotion.validate_receipts([receipt()], ['frontend', 'spring-boot'], B, '42', REGISTRY)

    def test_receipt_from_a_different_run_or_commit_is_rejected(self):
        for bad in (receipt(run='41'), receipt(sha=C), receipt(digest='unknown'),
                    receipt(image='evil.example/emr/frontend:sha-bbbbbbb')):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                promotion.validate_receipts([bad], ['frontend'], B, '42', REGISTRY)

    def test_duplicate_receipts_do_not_hide_inconsistent_publication(self):
        with self.assertRaises(ValueError):
            promotion.validate_receipts([receipt(), receipt(digest='sha256:' + '2' * 64)],
                                        ['frontend'], B, '42', REGISTRY)

    def test_empty_or_unknown_build_matrix_is_rejected(self):
        for expected in ([], ['not-a-service'], ['frontend', 'frontend']):
            with self.subTest(expected=expected), self.assertRaises(ValueError):
                promotion.validate_receipts([receipt()], expected, B, '42', REGISTRY)

    def test_pr_body_preserves_human_notes_and_contains_all_pending_images(self):
        pending = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        result = self.plan(self.pending(pending), ('spring-boot',), C)
        original = '사람이 남긴 검토 메모\n' + promotion.BODY_START + '\nold\n' + promotion.BODY_END
        body = promotion.pr_body(result, {name: DIGEST for name in result['changed']}, '42', original)
        self.assertTrue(body.startswith('사람이 남긴 검토 메모\n'))
        self.assertIn('frontend', body)
        self.assertIn('spring-boot', body)
        self.assertIn('sha-bbbbbbb', body)
        self.assertIn('sha-ccccccc', body)
        self.assertIn(DIGEST, body)


class GitHubWriteTests(unittest.TestCase):
    def setUp(self):
        self.assertTrue(promotion is not None and hasattr(promotion, 'GitHub'),
                        'GitHub PR 생성/갱신 기능이 아직 구현되지 않았습니다.')
        self.state = snapshot()
        self.plan = promotion.plan_update(self.state, {'frontend': receipt()}, B, LinearHistory())
        self.body = promotion.pr_body(self.plan, {'frontend': DIGEST}, '42')
        self.refs = {'release': self.state['base_sha']}
        self.pulls = []
        self.trees = []
        self.commits = []
        self.write_paths = []
        self.before_write = None
        self.api = promotion.GitHub('test-token-never-sent')
        self.api.request = self.request

    def request(self, method, path, data=None, missing=False):
        if method != 'GET':
            self.write_paths.append((method, path))
        if path.startswith('git/ref/heads/'):
            name = path.removeprefix('git/ref/heads/')
            sha = self.refs.get(name)
            if sha:
                return {'object': {'sha': sha}}
            if missing:
                return None
            raise AssertionError('필수 ref 누락')
        if method == 'GET' and path.startswith('pulls?'):
            return [copy.deepcopy(pr) for pr in self.pulls if pr['state'] == 'open']
        if method == 'GET' and path.startswith('pulls/'):
            return copy.deepcopy(next(pr for pr in self.pulls if pr['number'] == int(path.split('/')[1])))
        if method == 'POST' and path == 'git/trees':
            self.trees.append(copy.deepcopy(data))
            return {'sha': '4' * 40}
        if method == 'POST' and path == 'git/commits':
            self.commits.append(copy.deepcopy(data))
            return {'sha': '5' * 40}
        if method == 'POST' and path == 'git/refs':
            name = data['ref'].removeprefix('refs/heads/')
            self.assertNotIn(name, self.refs)
            self.refs[name] = data['sha']
            return {'object': {'sha': data['sha']}}
        if method == 'PATCH' and path.startswith('git/refs/heads/'):
            self.assertIs(data['force'], False)
            name = path.removeprefix('git/refs/heads/')
            self.assertIn(self.refs[name], self.commits[-1]['parents'])
            self.refs[name] = data['sha']
            return {'object': {'sha': data['sha']}}
        if method == 'POST' and path == 'pulls':
            self.assertEqual(data['base'], 'release')
            self.assertTrue(promotion.managed_branch(data['head']))
            pr = dict(number=8, state='open', merged_at=None, body=data['body'], html_url='https://example.test/8',
                      head={'ref': data['head'], 'repo': {'full_name': promotion.GITOPS_REPO}})
            self.pulls.append(pr)
            return copy.deepcopy(pr)
        if method == 'PATCH' and path.startswith('pulls/'):
            pr = next(pr for pr in self.pulls if pr['number'] == int(path.split('/')[1]))
            pr.update(data)
            return copy.deepcopy(pr)
        raise AssertionError(f'예상하지 않은 GitHub 요청: {method} {path}')

    def pending(self):
        self.refs[promotion.BRANCH] = '3' * 40
        pr = dict(number=7, state='open', merged_at=None, body=self.body, html_url='https://example.test/7',
                  head={'ref': promotion.BRANCH, 'repo': {'full_name': promotion.GITOPS_REPO}})
        self.pulls.append(pr)
        self.state.update(head_sha='3' * 40, head_values=self.plan['values'], ancestor_values=BASE,
                          head_source=B, head_proposal_id=self.plan['proposal_id'], pr=copy.deepcopy(pr))

    def test_new_release_writes_only_values_and_opens_a_manual_merge_pr(self):
        self.assertEqual(self.api.publish(self.state, self.plan, self.body), 'https://example.test/8')
        self.assertEqual(self.refs['release'], '1' * 40)
        self.assertEqual(self.trees[0]['base_tree'], '2' * 40)
        self.assertEqual([item['path'] for item in self.trees[0]['tree']], ['envs/prod/values.yaml'])
        self.assertEqual(self.trees[0]['tree'][0]['content'], self.plan['values'])
        self.assertEqual(len(self.pulls), 1)
        self.assertEqual(self.pulls[0]['state'], 'open')
        self.assertFalse(any('/merge' in path or 'main' in path for _, path in self.write_paths))

    def test_retry_reuses_the_same_open_pr_without_another_commit(self):
        self.pending()
        self.assertEqual(self.api.publish(self.state, self.plan, self.body), 'https://example.test/7')
        self.assertEqual(len(self.pulls), 1)
        self.assertEqual(self.commits, [])

    def test_existing_branch_update_is_fast_forward_and_keeps_latest_main_tree(self):
        self.pending()
        plan = promotion.plan_update(self.state, {'spring-boot': receipt('spring-boot', C)}, C, LinearHistory())
        body = promotion.pr_body(plan, {name: DIGEST for name in plan['changed']}, '43', self.body)
        self.api.publish(self.state, plan, body)
        self.assertEqual(self.refs['release'], '1' * 40)
        self.assertEqual(len(self.pulls), 1)
        self.assertIn('3' * 40, self.commits[0]['parents'])
        self.assertIn('1' * 40, self.commits[0]['parents'])
        self.assertIn('EMR-Source: ' + C, self.commits[0]['message'])

    def test_changed_main_is_detected_before_any_write(self):
        self.refs['release'] = '9' * 40
        with self.assertRaisesRegex(ValueError, '변경'):
            self.api.publish(self.state, self.plan, self.body)
        self.assertEqual(self.write_paths, [])

    def test_changed_pending_branch_is_not_overwritten(self):
        self.pending()
        self.refs[promotion.BRANCH] = '9' * 40
        with self.assertRaisesRegex(ValueError, '변경'):
            self.api.publish(self.state, self.plan, self.body)
        self.assertEqual(self.write_paths, [])

    def test_human_closed_the_pr_before_write_stops_publication(self):
        self.pending()
        self.pulls[0]['state'] = 'closed'
        with self.assertRaisesRegex(ValueError, 'PR'):
            self.api.publish(self.state, self.plan, self.body)
        self.assertEqual(self.write_paths, [])

    def test_branch_write_then_pr_creation_failure_is_recoverable(self):
        original = self.api.request
        def fail_create(method, path, data=None, missing=False):
            if method == 'POST' and path == 'pulls':
                raise ValueError('일시적인 PR 생성 실패')
            return original(method, path, data, missing)
        self.api.request = fail_create
        with self.assertRaises(ValueError):
            self.api.publish(self.state, self.plan, self.body)
        self.assertEqual(self.refs[promotion.BRANCH], '5' * 40)
        self.assertEqual(self.pulls, [])
        self.state.update(head_sha='5' * 40, head_values=self.plan['values'], head_source=B,
                          head_proposal_id=self.plan['proposal_id'])
        self.api.request = original
        self.api.publish(self.state, self.plan, self.body)
        self.assertEqual(len(self.commits), 1)
        self.assertEqual(len(self.pulls), 1)


class SnapshotTests(unittest.TestCase):
    def read(self, pr_state='open', merged_at=None, branch='3' * 40, latest_pr_head='3' * 40,
             head_proposal=None, pr_proposal=P1):
        proposed = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        source = C if branch == '5' * 40 else B
        head_proposal = head_proposal or (P2 if branch == '5' * 40 else P1)
        self.pr = dict(number=7, state=pr_state, merged_at=merged_at,
                       head={'sha': latest_pr_head, 'ref': promotion.BRANCH, 'repo': {'full_name': promotion.GITOPS_REPO}},
                       merge_commit_sha='6' * 40 if merged_at else None,
                       body=promotion.BODY_START + f'\n<!-- EMR-Proposal: {pr_proposal} -->\n<!-- EMR-Source: {B} -->\n'
                            + promotion.BODY_END, html_url='https://example.test/7')
        self.responses = {
            'git/ref/heads/release': {'object': {'sha': '1' * 40}},
            'git/ref/heads/' + promotion.BRANCH: {'object': {'sha': branch}} if branch else None,
            'git/commits/' + '1' * 40: {'tree': {'sha': '2' * 40}},
            'git/commits/' + '3' * 40: {'message': promotion.MARKER + '\nEMR-Source: ' + B + '\nEMR-Proposal: ' + P1},
            'git/commits/' + '5' * 40: {'message': promotion.MARKER + '\nEMR-Source: ' + source + '\nEMR-Proposal: ' + head_proposal},
            'pulls/7': self.pr,
        }
        for sha, text in [('1' * 40, BASE), ('3' * 40, proposed),
                          ('5' * 40, edit(proposed, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc')),
                          ('6' * 40, proposed)]:
            self.responses[f'contents/{promotion.VALUES_PATH}?ref={sha}'] = dict(
                type='file', encoding='base64', content=base64.b64encode(text.encode()).decode())
        if branch:
            self.responses[f'compare/{"1" * 40}...{branch}'] = {
                'files': [{'filename': promotion.VALUES_PATH}], 'merge_base_commit': {'sha': '1' * 40}}
        api = promotion.GitHub('test-token')
        def request(method, path, data=None, missing=False):
            self.assertEqual(method, 'GET')
            if path.startswith('pulls?'):
                return [copy.deepcopy(self.pr)] if ('state=all' in path or pr_state == 'open') else []
            if path.startswith('git/ref/heads/') and path not in self.responses and missing:
                return None
            return copy.deepcopy(self.responses[path])
        api.request = request
        return api

    def test_open_pr_reads_current_main_pending_values_and_their_common_base(self):
        state = self.read().snapshot()
        self.assertEqual(state['pr']['number'], 7)
        self.assertEqual(state['ancestor_values'], BASE)
        self.assertEqual(state['head_source'], B)

    def test_rejection_survives_deleting_the_pr_branch(self):
        state = self.read('closed', branch=None).snapshot()
        result = promotion.plan_update(state, {'frontend': receipt()}, B, LinearHistory())
        self.assertEqual(result['status'], 'rejected')

    def test_uncreated_next_pr_after_previous_merge_preserves_orphaned_pending_images(self):
        state = self.read('closed', '2026-09-07T12:00:00Z', branch='5' * 40).snapshot()
        result = promotion.plan_update(state, {'llm-gateway': receipt('llm-gateway', D)}, D, LinearHistory())
        self.assertIn('frontend', result['changed'])
        self.assertIn('spring-boot', result['changed'])
        self.assertIn('llm-gateway', result['changed'])

    def test_human_commit_is_not_treated_as_an_automated_pending_release(self):
        api = self.read()
        self.responses['git/commits/' + '3' * 40]['message'] = '사람이 수정한 커밋'
        with self.assertRaisesRegex(ValueError, '사람이 작성한 커밋'):
            api.snapshot()

    def test_rejected_pr_then_failed_new_pr_creation_recovers_without_head_sha_assumptions(self):
        api = self.read('closed', branch='5' * 40, latest_pr_head='5' * 40)
        text = edit(BASE, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc')
        self.responses[f'contents/{promotion.VALUES_PATH}?ref={"5" * 40}']['content'] = base64.b64encode(text.encode()).decode()
        state = api.snapshot()
        retried = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C)}, C, LinearHistory())
        self.assertEqual(retried['status'], 'update')
        later = promotion.plan_update(state, {'llm-gateway': receipt('llm-gateway', D)}, D, LinearHistory())
        self.assertIn('spring-boot', later['changed'])
        self.assertNotIn('frontend', later['changed'])

    def test_rejection_matches_proposal_id_even_when_closed_head_sha_drifts(self):
        state = self.read('closed', branch='5' * 40, latest_pr_head='3' * 40, head_proposal=P1).snapshot()
        result = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C)}, C, LinearHistory())
        self.assertEqual(result['status'], 'rejected')

    def test_commit_landing_after_pr_merge_preserves_only_unmerged_services(self):
        api = self.read('closed', '2026-09-07T12:00:00Z', branch='5' * 40,
                        latest_pr_head='5' * 40, head_proposal=P1)
        merged = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        self.responses[f'contents/{promotion.VALUES_PATH}?ref={"1" * 40}']['content'] = base64.b64encode(merged.encode()).decode()
        state = api.snapshot()
        result = promotion.plan_update(state, {'llm-gateway': receipt('llm-gateway', D)}, D, LinearHistory())
        self.assertEqual(set(result['changed']), {'spring-boot', 'llm-gateway'})

    def test_completed_merge_does_not_resurrect_a_later_manual_rollback(self):
        state = self.read('closed', '2026-09-07T12:00:00Z').snapshot()
        result = promotion.plan_update(state, {'llm-gateway': receipt('llm-gateway', C)}, C, LinearHistory())
        self.assertEqual(set(result['changed']), {'llm-gateway'})

    def test_deleted_branch_rejection_uses_final_commit_even_when_pr_body_update_failed(self):
        api = self.read('closed', branch=None, latest_pr_head='5' * 40)
        self.responses['git/commits/' + '5' * 40]['message'] = (
            promotion.MARKER + '\nEMR-Source: ' + C + '\nEMR-Proposal: ' + P1)
        state = api.snapshot()
        result = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C)}, C, LinearHistory())
        self.assertEqual(result['status'], 'rejected')

    def test_deleted_branch_rejection_does_not_regress_a_newer_body_source(self):
        api = self.read('closed', branch=None)
        self.pr['body'] = self.pr['body'].replace('EMR-Source: ' + B, 'EMR-Source: ' + C)
        state = api.snapshot()
        result = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C)}, C, LinearHistory())
        self.assertEqual(result['status'], 'rejected')

    def test_deleted_branch_with_unrelated_closed_head_evidence_fails_closed(self):
        api = self.read('closed', branch=None, latest_pr_head='5' * 40)
        self.responses['git/commits/' + '5' * 40]['message'] = (
            promotion.MARKER + '\nEMR-Source: ' + C + '\nEMR-Proposal: ' + P2)
        with self.assertRaisesRegex(ValueError, '종료 PR'):
            api.snapshot()


class EndToEndPromotionTests(unittest.TestCase):
    def test_ecr_digest_mismatch_prevents_any_github_access(self):
        class NoGitHub:
            def snapshot(self):
                raise AssertionError('검증 실패 후 GitHub에 접근하면 안 됩니다.')
        with self.assertRaisesRegex(ValueError, 'digest 불일치'):
            promotion.promote({'frontend': receipt()}, B, '42', NoGitHub(), LinearHistory(),
                              digest_lookup=lambda *_: 'sha256:' + '2' * 64)

    def test_dry_run_checks_pending_images_but_does_not_write_a_pr(self):
        class ReadOnly:
            def snapshot(self):
                return snapshot()
            def publish(self, *_):
                raise AssertionError('dry-run에서 PR을 쓰면 안 됩니다.')
        result = promotion.promote({'frontend': receipt()}, B, '42', ReadOnly(), LinearHistory(),
                                   digest_lookup=lambda *_: DIGEST, dry_run=True)
        self.assertIn('sha-bbbbbbb', result)

    def test_unknown_or_missing_ecr_pending_image_prevents_pr_update(self):
        class ReadOnly:
            def snapshot(self):
                proposed = edit(BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
                return snapshot(head_sha='3' * 40, head_values=proposed, ancestor_values=BASE, head_source=B)
            def publish(self, *_):
                raise AssertionError('없는 이미지가 포함된 PR을 쓰면 안 됩니다.')
        def lookup(service, tag):
            if service == 'frontend':
                raise ValueError('이미지가 삭제됨')
            return DIGEST
        with self.assertRaisesRegex(ValueError, '이미지가 삭제됨'):
            promotion.promote({'spring-boot': receipt('spring-boot', C)}, C, '43', ReadOnly(), LinearHistory(),
                              digest_lookup=lookup)

    def test_pr_and_dispatch_entrypoints_reject_before_recording_or_authentication(self):
        script = Path(__file__).with_name('gitops_promote.py')
        for event, ref in [('pull_request', 'refs/pull/1/merge'), ('workflow_dispatch', 'refs/heads/release'),
                           ('push', 'refs/heads/feature')]:
            with self.subTest(event=event, ref=ref), tempfile.TemporaryDirectory() as directory:
                env = dict(os.environ, GITHUB_REPOSITORY=promotion.APP_REPO, GITHUB_EVENT_NAME=event, GITHUB_REF=ref)
                result = subprocess.run([sys.executable, str(script), 'record', '--directory', directory],
                                        env=env, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(list(Path(directory).iterdir()), [])

    def test_successful_record_can_be_read_as_publication_evidence(self):
        script = Path(__file__).with_name('gitops_promote.py')
        with tempfile.TemporaryDirectory() as directory:
            env = dict(os.environ, GITHUB_REPOSITORY=promotion.APP_REPO, GITHUB_EVENT_NAME='push',
                       GITHUB_REF='refs/heads/release', GITHUB_SHA=B, GITHUB_RUN_ID='42', ECR_REGISTRY=REGISTRY,
                       IMAGE_SERVICE='frontend', IMAGE_REF=receipt()['image'], IMAGE_DIGEST=DIGEST)
            subprocess.run([sys.executable, str(script), 'record', '--directory', directory], env=env, check=True)
            record = json.loads((Path(directory) / 'frontend.json').read_text(encoding='utf-8'))
            self.assertEqual(record, receipt())


class WorkflowBoundaryTests(unittest.TestCase):
    def test_all_build_images_are_registered_for_promotion(self):
        source = Path(__file__).parents[1].joinpath('workflows/ci.yml').read_text(encoding='utf-8')
        all_images = json.loads(re.search(r"^\s*ALL='(\[.*\])'", source, re.M)[1])
        self.assertEqual(set(all_images), set(promotion.PATHS))

    def setUp(self):
        import yaml
        self.workflow = yaml.safe_load(Path(__file__).parents[1].joinpath('workflows/ci.yml').read_text(encoding='utf-8'))
        self.jobs = self.workflow['jobs']

    def test_multiple_pending_main_runs_and_promotions_are_preserved(self):
        # cancel-in-progress:false alone still replaces a previous pending run.
        for concurrency in (self.workflow['concurrency'], self.jobs['gitops-pr']['concurrency'],
                            self.jobs['deploy-approval']['concurrency']):
            with self.subTest(group=concurrency['group']):
                self.assertEqual(concurrency.get('queue'), 'max')
                self.assertIs(concurrency.get('cancel-in-progress', False), False)

    def test_promotion_runs_only_after_main_publication_and_all_checks(self):
        context = {'github.event_name': 'push', 'github.ref': 'refs/heads/release',
                   'needs.ci-gate.result': 'success', 'needs.build-push.result': 'success',
                   'needs.deploy-approval.result': 'success',
                   'needs.changes.outputs.services': '["frontend"]', 'vars.RELEASE_AWS_CI_ROLE_ARN': 'configured'}
        cases = [(context, True)]
        for key, value in [('github.event_name', 'pull_request'), ('github.event_name', 'workflow_dispatch'),
                           ('github.ref', 'refs/heads/feature'), ('needs.ci-gate.result', 'failure'),
                           ('needs.ci-gate.result', 'cancelled'), ('needs.build-push.result', 'skipped'),
                           ('needs.build-push.result', 'failure'), ('needs.changes.outputs.services', '[]'),
                           # 2인 승인이 없으면 배포 PR 도 없다. 건너뛴 게이트가
                           # 승인을 대신하지 않는다.
                           ('needs.deploy-approval.result', 'skipped'),
                           ('needs.deploy-approval.result', 'failure'),
                           ('needs.deploy-approval.result', 'cancelled'),
                           ('vars.RELEASE_AWS_CI_ROLE_ARN', '')]:
            cases.append((dict(context, **{key: value}), False))
        expression = self.jobs['gitops-pr']['if']
        def evaluate(node):
            if isinstance(node, ast.Constant):
                return node.value
            if isinstance(node, ast.BoolOp) and isinstance(node.op, ast.And):
                return all(evaluate(value) for value in node.values)
            if isinstance(node, ast.Compare) and len(node.ops) == 1:
                left, right = evaluate(node.left), evaluate(node.comparators[0])
                if isinstance(node.ops[0], ast.Eq):
                    return left == right
                if isinstance(node.ops[0], ast.NotEq):
                    return left != right
            raise AssertionError('검증되지 않은 작업 조건식')
        for values, expected in cases:
            with self.subTest(context=values):
                expr = ' '.join(expression.split()).replace('always()', 'True').replace('&&', 'and')
                for key in sorted(values, key=len, reverse=True):
                    expr = expr.replace(key, repr(values[key]))
                self.assertEqual(evaluate(ast.parse(expr, mode='eval').body), expected)

    def test_final_gate_rejects_failed_e2e_or_promotion_tests(self):
        original = self.jobs['ci-gate']['steps'][0]['run']
        for failed in (None, 'e2e', 'dr', 'gitops-tests', 'build-push'):
            with self.subTest(failed=failed):
                result = {name: 'success' for name in self.jobs['ci-gate']['needs']}
                if failed:
                    result[failed] = 'failure'
                script = re.sub(r'\$\{\{\s*needs\.([\w-]+)\.result\s*\}\}',
                                lambda match: result[match.group(1)], original)
                run = subprocess.run(['bash', '-s'], input=script.encode('utf-8'), capture_output=True)
                self.assertEqual(run.returncode == 0, failed is None, run.stderr.decode('utf-8', errors='replace'))


class RealGitHistoryTests(unittest.TestCase):
    def test_commit_ancestry_and_abbreviated_sha_with_a_real_repository(self):
        with tempfile.TemporaryDirectory() as directory:
            def git(*args):
                return subprocess.run(['git', '-C', directory, *args], check=True, capture_output=True,
                                      text=True, encoding='utf-8').stdout.strip()
            git('init', '-b', 'release')
            git('-c', 'user.name=CI test', '-c', 'user.email=ci@example.invalid', 'commit', '--allow-empty', '-m', 'base')
            old = git('rev-parse', 'HEAD')
            git('-c', 'user.name=CI test', '-c', 'user.email=ci@example.invalid', 'commit', '--allow-empty', '-m', 'next')
            new = git('rev-parse', 'HEAD')
            current = Path.cwd()
            try:
                os.chdir(directory)
                history = promotion.GitHistory()
                self.assertEqual(history.resolve(new[:7]), new)
                self.assertTrue(history.ancestor(old, new))
                self.assertFalse(history.ancestor(new, old))
                self.assertEqual(promotion.newer_sha(new, old, history), new)
            finally:
                os.chdir(current)


if __name__ == '__main__':
    unittest.main()

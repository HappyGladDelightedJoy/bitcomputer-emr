"""운영 결정 후 실제 재개와 이전 제안 재등장 방지를 검사한다."""
import base64
import copy
import json
import unittest
from datetime import datetime, timezone
from unittest.mock import patch
from pathlib import Path

import promotion_config as config
import gitops_job_recovery as recovery
import gitops_promote as promotion
from test_gitops_job_recovery import FakeActions
from test_gitops_promote import B, C, P1, receipt, LinearHistory
import test_gitops_promote as fixtures

try:
    from promotion_decisions import Decisions, load_decisions, DECISIONS_PATH
except ImportError:
    Decisions = None


def data(action='abandon'):
    item = dict(run_id=1, source_sha=B, services=['frontend'], action=action, reason='게시 기록 만료')
    if action == 'supersede':
        item.update(replacement_run_id=3, replacement_sha=C)
    return dict(schema=1, runs=[item], proposals=[])


class DecisionTests(unittest.TestCase):
    def setUp(self):
        self.assertIsNotNone(Decisions, '운영 결정에 따른 복구 경로가 없습니다.')

    def api(self, policy):
        api = FakeActions()
        api.decisions = policy
        api.add(1, head_sha=B, created_at='2026-07-01T00:00:00Z')
        api.add(3, head_sha=C)
        return api

    def test_expired_abandoned_run_no_longer_blocks_next_service(self):
        api = self.api(Decisions(data()))
        recovery.ensure_no_pending(api, 3, records={'spring-boot': receipt('spring-boot', C, '3')})
        self.assertEqual(recovery.recover(api, 3, now=datetime(2026, 9, 8, tzinfo=timezone.utc),
                                         clock=lambda: api.clock, sleep=api.sleep), 'recovered')
        self.assertEqual([run for run, _ in api.posts], [3])

    def test_abandoned_run_is_not_retried_or_published_again(self):
        policy = Decisions(data())
        api = self.api(policy)
        self.assertTrue(policy.stopped(1, B))
        self.assertEqual(recovery.recover(api, 1), 'ignored')
        self.assertEqual(api.posts, [])

    def test_superseding_run_must_cover_the_abandoned_services(self):
        api = self.api(Decisions(data('supersede')))
        with self.assertRaisesRegex(ValueError, '대체'):
            recovery.ensure_no_pending(api, 3, records={'spring-boot': receipt('spring-boot', C, '3')})
        recovery.ensure_no_pending(api, 3, records={'frontend': receipt('frontend', C, '3')})

    def test_failed_gate_cannot_authorize_replacement(self):
        api = self.api(Decisions(data('supersede')))
        api.job_data[3]['ci-gate']['conclusion'] = 'failure'
        with self.assertRaises(ValueError):
            recovery.ensure_no_pending(api, 3, records={'frontend': receipt('frontend', C, '3')})

    def test_other_run_cannot_claim_an_unfinished_replacement(self):
        api = self.api(Decisions(data('supersede')))
        api.add(4, head_sha='d' * 40)
        with self.assertRaises(ValueError):
            recovery.ensure_no_pending(api, 4)

    def test_wrong_sha_duplicate_ids_and_replacement_cycles_are_rejected(self):
        policy = Decisions(data())
        with self.assertRaises(ValueError):
            policy.stopped(1, C)
        for mutate in (
            lambda value: value['runs'].append(copy.deepcopy(value['runs'][0])),
            lambda value: value['runs'][0].update(reason=''),
            lambda value: value['runs'][0].update(action='skip-everything'),
            lambda value: value['runs'][0].update(services=['unknown']),
            lambda value: value['runs'][0].update(action='supersede', replacement_run_id=1, replacement_sha=C)):
            value = data()
            mutate(value)
            with self.assertRaises(ValueError):
                Decisions(value)

    def test_policy_reads_latest_main_file_by_immutable_commit(self):
        calls = []
        def read(method, path):
            calls.append((method, path))
            if path == 'git/ref/heads/release':
                return {'object': {'sha': 'f' * 40}}
            self.assertEqual(path, 'contents/' + DECISIONS_PATH + '?ref=' + 'f' * 40)
            return dict(type='file', encoding='base64', sha='e' * 40,
                        content=base64.b64encode(json.dumps(data()).encode()).decode())
        policy = load_decisions(read)
        self.assertTrue(policy.stopped(1, B))
        self.assertEqual(policy.revision, 'e' * 40)
        self.assertEqual(len(calls), 2)

    def test_decision_change_after_read_prevents_writes(self):
        policy = Decisions(data(), revision='e' * 40)
        with self.assertRaisesRegex(ValueError, '변경'):
            policy.ensure_current(Decisions(data(), revision='f' * 40))

    def test_local_validation_rejects_duplicate_json_keys_and_wrong_container_types(self):
        from promotion_decisions import parse_decisions
        with self.assertRaisesRegex(ValueError, '중복'):
            parse_decisions('{"schema":1,"schema":1,"runs":[],"proposals":[]}')
        for value in ([], {'schema': True, 'runs': [], 'proposals': []},
                      {'schema': 1, 'runs': {}, 'proposals': []}):
            with self.subTest(value=value), self.assertRaises(ValueError):
                Decisions(value)

    def test_replacement_cannot_take_the_queue_position_of_a_foreign_original(self):
        api = self.api(Decisions(data('supersede')))
        api.data[1]['head_repository'] = {'full_name': 'foreign/repository'}
        with self.assertRaises(ValueError):
            recovery.ensure_no_pending(api, 3, records={'frontend': receipt('frontend', C, '3')})

    def retired_fixture(self, *, manual=False, opened=False):
        value = data()
        value['proposals'] = [dict(number=7, head_sha='3' * 40, source_sha=B, run_ids=[1],
                                   action='handoff', reason='수동 PR로 인수')]
        fixture = fixtures.SnapshotTests()
        api = fixture.read('open' if opened else 'closed')
        fixture.pr['head']['ref'] = promotion.BRANCH
        fixture.pr['body'] = '수동 검토 메모 (자동 마커 없음)'
        if manual:
            fixture.responses['git/commits/' + '3' * 40]['message'] = 'manual edit'
        api.decisions = Decisions(value)
        api.run_id = '3'
        return fixture, api

    def test_retired_damaged_pr_does_not_block_new_proposal(self):
        for manual in (False, True):
            fixture, api = self.retired_fixture(manual=manual)
            state = api.snapshot()
            plan = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C, '3')}, C, LinearHistory())
            self.assertEqual(set(plan['changed']), {'spring-boot'})
            self.assertNotEqual(state['write_branch'], promotion.BRANCH)
            self.assertIsNone(state['write_head_sha'])

    def test_retired_open_human_pr_is_preserved_while_new_proposal_is_planned(self):
        fixture, api = self.retired_fixture(manual=True, opened=True)
        state = api.snapshot()
        self.assertIsNone(state['pr'])
        self.assertEqual(fixture.pr['state'], 'open')

    def test_retirement_does_not_allow_an_old_source_to_return(self):
        _, api = self.retired_fixture(manual=True)
        state = api.snapshot()
        self.assertEqual(promotion.plan_update(state, {'frontend': receipt()}, B, LinearHistory())['status'], 'rejected')

    def test_human_can_keep_working_after_retirement_without_blocking_automation(self):
        fixture, api = self.retired_fixture()
        fixture.pr['head']['sha'] = '4' * 40
        self.assertIsNone(api.snapshot()['pr'])

    def test_later_worker_recovers_replacement_before_current_run(self):
        api = self.api(Decisions(data('supersede')))
        api.add(2, head_sha='e' * 40)
        api.add(4, head_sha='d' * 40)
        records = {2: {'spring-boot': receipt('spring-boot', 'e' * 40, '2')},
                   3: {'frontend': receipt('frontend', C, '3')},
                   4: {'seeder': receipt('seeder', 'd' * 40, '4')}}
        original = api.rerun
        def rerun(run, job):
            # 재실행된 잡도 실제 선행 장벽을 통과해야 한다. 성공 응답만 가정하지 않는다.
            recovery.ensure_no_pending(api, run['id'], records[run['id']])
            original(run, job)
        api.rerun = rerun
        self.assertEqual(recovery.recover(api, 4, now=datetime(2026,9,8,tzinfo=timezone.utc),
                                         clock=lambda: api.clock, sleep=api.sleep), 'recovered')
        self.assertEqual([run for run, _ in api.posts], [3, 2, 4])

    def test_normal_closed_proposal_uses_fresh_branch_from_main(self):
        fixture = fixtures.SnapshotTests()
        api = fixture.read('closed')
        api.run_id = '3'
        state = api.snapshot()
        self.assertEqual(state['write_branch'], promotion.BRANCH + '-3')
        self.assertIsNone(state['write_head_sha'])

    def test_retired_pr_actual_publish_preserves_human_branch(self):
        fixture, api = self.retired_fixture(manual=True)
        state = api.snapshot()
        plan = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C, '3')}, C, LinearHistory())
        writer = fixtures.GitHubWriteTests()
        writer.setUp()
        writer.refs[promotion.BRANCH] = '3' * 40
        writer.api.decisions = api.decisions
        writer.api.publish(state, plan, 'new proposal')
        self.assertEqual(writer.refs[promotion.BRANCH], '3' * 40)
        self.assertIn(promotion.BRANCH + '-3', writer.refs)
        self.assertEqual(writer.commits[0]['parents'], ['1' * 40])

    def test_workflow_key_is_environment_scoped_and_token_is_repo_scoped(self):
        import yaml
        workflow = yaml.safe_load(Path(__file__).parents[1].joinpath('workflows/ci.yml').read_text(encoding='utf-8'))
        job = workflow['jobs']['gitops-pr']
        self.assertEqual(job.get('environment'), 'gitops-prod')
        token = [step for step in job['steps'] if step.get('uses', '').startswith('actions/create-github-app-token@')]
        self.assertEqual(len(token), 1)
        inputs = token[0]['with']
        self.assertEqual(inputs['repositories'], 'bitcomputer-gitops')
        self.assertEqual(inputs['permission-contents'], 'write')
        self.assertEqual(inputs['permission-pull-requests'], 'write')
        self.assertFalse(any('${{ secrets.GITOPS_TOKEN }}' in str(step) for step in job['steps']))
        self.assertFalse(any('amazon-ecr-login' in step.get('uses', '') for step in job['steps']))

    def test_workflow_job_name_matches_the_shared_constant(self):
        # 잡 이름은 복구 워커가 실행 목록에서 이 잡을 찾는 열쇠다. ci.yml 에서만
        # 바꾸면 워커가 잡을 못 찾고, 상수에서만 바꾸면 조회가 빗나간다.
        import yaml
        workflow = yaml.safe_load(Path(__file__).parents[1].joinpath('workflows/ci.yml').read_text(encoding='utf-8'))
        self.assertEqual(workflow['jobs']['gitops-pr']['name'], config.GITOPS_PR_JOB_NAME)
        self.assertEqual(recovery.PROFILES[config.APP_REPO]['job'], config.GITOPS_PR_JOB_NAME)

    def test_python_version_is_fixed_before_the_first_python_step(self):
        # setup-python 이 decision 뒤에 있거나 decision 결과를 조건으로 달면,
        # status 가 러너 기본 python 으로 돌아 3.11 고정을 벗어난다.
        import yaml
        workflow = yaml.safe_load(Path(__file__).parents[1].joinpath('workflows/ci.yml').read_text(encoding='utf-8'))
        steps = workflow['jobs']['gitops-pr']['steps']
        setup = next(i for i, step in enumerate(steps) if step.get('uses', '').startswith('actions/setup-python@'))
        first_python = next(i for i, step in enumerate(steps) if 'python ' in str(step.get('run', '')))
        self.assertLess(setup, first_python)
        self.assertNotIn('if', steps[setup])
        self.assertEqual(steps[setup]['with']['python-version'], '3.11')

    def test_service_paths_have_one_definition(self):
        # 서비스 목록이 두 곳에 있으면 하나를 늘렸을 때 다른 쪽이 조용히 뒤진다.
        self.assertIs(promotion.PATHS, config.PATHS)
        self.assertEqual(config.SERVICES, frozenset(config.PATHS))
        self.assertEqual(len({path for paths in config.PATHS.values() for path in paths}), 9)

    def test_abandoned_tag_in_existing_open_pr_is_removed_from_next_proposal(self):
        fixture = fixtures.SnapshotTests()
        api = fixture.read()
        api.decisions = Decisions(data())
        state = api.snapshot()
        plan = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C, '3')}, C, LinearHistory())
        self.assertEqual(set(plan['changed']), {'spring-boot'})
        self.assertEqual(promotion.read_tags(plan['values'])['frontend'], 'sha-aaaaaaa')

    def test_abandonment_does_not_roll_back_an_already_merged_main_tag(self):
        fixture = fixtures.SnapshotTests()
        api = fixture.read('closed')
        api.decisions = Decisions(data())
        main = fixtures.edit(fixtures.BASE, 'frontend', 'sha-aaaaaaa', 'sha-bbbbbbb')
        fixture.responses[f'contents/{promotion.VALUES_PATH}?ref={"1" * 40}']['content'] = base64.b64encode(main.encode()).decode()
        state = api.snapshot()
        plan = promotion.plan_update(state, {'spring-boot': receipt('spring-boot', C, '3')}, C, LinearHistory())
        self.assertEqual(promotion.read_tags(plan['values'])['frontend'], 'sha-bbbbbbb')

    def test_abandoned_pending_tag_is_actually_removed_when_current_tag_is_already_on_main(self):
        writer = fixtures.GitHubWriteTests()
        writer.setUp()
        writer.pending()
        writer.api.decisions = Decisions(data())
        writer.state['omitted_tags'] = {'frontend': {'sha-bbbbbbb'}}
        writer.state['base_values'] = fixtures.edit(fixtures.BASE, 'spring-boot', 'sha-aaaaaaa', 'sha-ccccccc')
        writer.api.snapshot = lambda: writer.state
        result = promotion.promote({'spring-boot': receipt('spring-boot', C, '3')}, C, '3',
                                   writer.api, LinearHistory(), lambda *_: fixtures.DIGEST)
        self.assertEqual(result, 'https://example.test/7')
        self.assertEqual(len(writer.pulls), 1)
        self.assertEqual(promotion.read_tags(writer.trees[-1]['tree'][0]['content'])['frontend'], 'sha-aaaaaaa')
        self.assertEqual(writer.refs[promotion.BRANCH], '5' * 40)

    def test_no_empty_pr_is_created_when_nothing_remains_to_propose(self):
        state = fixtures.snapshot(base_values=fixtures.edit(fixtures.BASE, 'frontend', 'sha-aaaaaaa', 'sha-ccccccc'))
        plan = promotion.plan_update(state, {'frontend': receipt('frontend', C, '3')}, C, LinearHistory())
        self.assertEqual(plan['status'], 'noop')

    def test_stopped_original_success_cannot_bypass_replacement_coverage(self):
        api = self.api(Decisions(data('supersede')))
        api.data[1]['conclusion'] = 'success'
        with self.assertRaisesRegex(ValueError, '대체'):
            recovery.ensure_no_pending(api, 3, records={'spring-boot': receipt('spring-boot', C, '3')})

    def test_policy_change_after_branch_write_prevents_pr_creation(self):
        writer = fixtures.GitHubWriteTests()
        writer.setUp()
        old = Decisions(revision='e' * 40)
        current = [old]
        writer.api.check_policy = lambda: old.ensure_current(current[0])
        original = writer.api.request
        def request(method, path, payload=None, missing=False):
            result = original(method, path, payload, missing)
            if method == 'POST' and path == 'git/refs':
                current[0] = Decisions(revision='f' * 40)
            return result
        writer.api.request = request
        with self.assertRaisesRegex(ValueError, '변경'):
            writer.api.publish(writer.state, writer.plan, writer.body)
        self.assertEqual(writer.pulls, [])


if __name__ == '__main__':
    unittest.main()

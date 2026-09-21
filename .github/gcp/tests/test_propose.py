import copy
import io
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch
import urllib.error

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import propose

OLD, NEW, LATEST = '1' * 40, '2' * 40, '3' * 40
REGISTRY = 'asia-northeast3-docker.pkg.dev/emr-example/emr-images'


def receipt(sha=NEW):
    return {service: {'image': f'{REGISTRY}/{service}@sha256:' + digit * 64,
                      'source_sha': sha, 'result': 'publish'}
            for service, digit in [('frontend', 'a'), ('spring-boot', 'b')]}


VALUES = f'''# Keep infrastructure and activation exactly as written.
appEnabled: false
revision: "{OLD}" # app source
chartVersion: 0.3.0
images:
  frontend: {REGISTRY}/frontend@sha256:{'c' * 64}
  springBoot: {REGISTRY}/spring-boot@sha256:{'d' * 64}
  sqlProxy: mirror/proxy@sha256:{'e' * 64}
sql:
  database: emr
'''


class History:
    def ancestor(self, old, new):
        if old not in (OLD, NEW, LATEST) or new not in (OLD, NEW, LATEST):
            raise ValueError('unknown or divergent source')
        return int(old[0]) <= int(new[0])


class FakeAPI:
    def __init__(self):
        self.refs = {'main': 'base'}
        self.values = {'base': VALUES}
        self.commits = {}
        self.prs = []
        self.writes = []
        self.extra_files = []

    def ref(self, branch):
        return self.refs.get(branch)

    def file(self, sha):
        return self.values[sha]

    def commit(self, sha):
        return self.commits[sha]

    def changed_files(self, base, head):
        return [propose.VALUES_PATH] + self.extra_files

    def pulls(self):
        return copy.deepcopy(self.prs)

    def create_branch(self, branch, base, content, message):
        if branch in self.refs:
            raise ValueError('branch collision')
        head = f'commit-{len(self.commits)}'
        self.refs[branch] = head
        self.values[head] = content
        self.commits[head] = {'message': message, 'parents': [{'sha': base}]}
        self.writes.append(('branch', branch))
        return head

    def create_pull(self, branch, title, body):
        pr = {'number': len(self.prs) + 1, 'state': 'open', 'merged_at': None,
              'head': {'ref': branch, 'repo': {'full_name': propose.GITOPS_REPO}},
              'base': {'ref': 'main'}, 'html_url': 'https://example.test/pr', 'body': body}
        self.prs.append(pr)
        self.writes.append(('pull', branch))
        return pr


class ProposalTests(unittest.TestCase):
    def setUp(self):
        self.api = FakeAPI()

    def run_proposal(self, sha=NEW, run_id='100', records=None):
        return propose.promote(self.api, History(), records or receipt(sha), sha, run_id, REGISTRY)

    def test_changes_only_two_images_and_revision_preserving_yaml(self):
        self.run_proposal()
        head = self.api.refs[propose.branch_name(NEW, '100')]
        result = self.api.values[head]
        parsed = yaml.safe_load(result)
        self.assertFalse(parsed['appEnabled'])
        self.assertEqual(parsed['revision'], NEW)
        self.assertIn('# app source', result)
        expected = copy.deepcopy(yaml.safe_load(VALUES))
        expected['revision'] = NEW
        expected['images']['frontend'] = receipt()['frontend']['image']
        expected['images']['springBoot'] = receipt()['spring-boot']['image']
        self.assertEqual(parsed, expected)
        self.assertIn('chartVersion: 0.3.0', result)
        self.assertEqual(len(self.api.writes), 2)

    def test_same_run_retry_is_read_only_and_does_not_duplicate_pr(self):
        first = self.run_proposal()
        self.api.writes.clear()
        self.assertEqual(self.run_proposal(), first)
        self.assertEqual(self.api.writes, [])

    def test_retry_after_branch_creation_recovers_only_missing_pr(self):
        with patch.object(self.api, 'create_pull', side_effect=ValueError('temporary API error')):
            with self.assertRaises(ValueError):
                self.run_proposal()
        self.api.writes.clear()
        self.run_proposal()
        self.assertEqual([kind for kind, _ in self.api.writes], ['pull'])

    def test_closed_proposal_not_reopened_and_new_source_starts_from_main(self):
        self.run_proposal()
        self.api.prs[0]['state'] = 'closed'
        old_branch = propose.branch_name(NEW, '100')
        old_head = self.api.refs[old_branch]
        self.api.values[old_head] += 'humanSetting: preserve-me\n'
        self.api.writes.clear()
        self.assertEqual(self.run_proposal()['status'], 'closed')
        self.assertEqual(self.run_proposal(run_id='101')['status'], 'rejected')
        self.run_proposal(sha=LATEST, run_id='102')
        new_head = self.api.refs[propose.branch_name(LATEST, '102')]
        self.assertNotIn('humanSetting', self.api.values[new_head])
        self.assertIn('humanSetting', self.api.values[old_head])

    def test_human_branch_commit_and_hidden_file_changes_fail_without_writes(self):
        self.run_proposal()
        head = self.api.refs[propose.branch_name(NEW, '100')]
        for change in ('message', 'extra-file', 'values'):
            with self.subTest(change=change):
                saved = copy.deepcopy(self.api)
                if change == 'message':
                    self.api.commits[head]['message'] = 'human adjustment'
                elif change == 'extra-file':
                    self.api.extra_files = ['envs/prod/values.yaml']
                else:
                    self.api.values[head] = self.api.values[head].replace('appEnabled: false', 'appEnabled: true')
                self.api.writes.clear()
                with self.assertRaises(ValueError):
                    self.run_proposal()
                self.assertEqual(self.api.writes, [])
                self.api = saved

    def test_stale_source_vs_main_or_newer_proposal_is_skipped(self):
        self.api.values['base'] = VALUES.replace(OLD, LATEST)
        self.assertEqual(self.run_proposal()['status'], 'stale')
        self.assertFalse(self.api.writes)
        self.api.values['base'] = VALUES
        self.run_proposal(sha=LATEST, run_id='200')
        self.api.writes.clear()
        self.assertEqual(self.run_proposal()['status'], 'stale')
        self.assertFalse(self.api.writes)

    def test_deleted_old_branch_still_blocks_stale_and_closed_source(self):
        self.run_proposal(sha=LATEST, run_id='200')
        del self.api.refs[propose.branch_name(LATEST, '200')]
        self.api.writes.clear()
        self.assertEqual(self.run_proposal()['status'], 'stale')
        self.assertFalse(self.api.writes)

    def test_closed_different_source_does_not_poison_future_proposals(self):
        for old_source in (LATEST, 'f' * 40):
            with self.subTest(old_source=old_source):
                self.api = FakeAPI()
                self.api.prs.append({'number': 77, 'state': 'closed', 'merged_at': None,
                                    'head': {'ref': propose.branch_name(old_source, '77'),
                                             'repo': {'full_name': propose.GITOPS_REPO}},
                                    'base': {'ref': 'main'}, 'html_url': 'https://example.test/77'})
                self.assertEqual(self.run_proposal()['status'], 'proposed')

    def test_closing_divergent_open_proposal_clears_barrier_without_deleting_it(self):
        self.api.prs.append({'number': 88, 'state': 'open', 'merged_at': None,
                            'head': {'ref': propose.branch_name('f' * 40, '88'),
                                     'repo': {'full_name': propose.GITOPS_REPO}},
                            'base': {'ref': 'main'}, 'html_url': 'https://example.test/88'})
        with self.assertRaisesRegex(ValueError, '#88'):
            self.run_proposal()
        self.assertFalse(self.api.writes)
        self.api.prs[0]['state'] = 'closed'
        self.assertEqual(self.run_proposal()['status'], 'proposed')
        self.assertEqual(self.api.prs[0]['number'], 88)

    def test_divergent_or_unknown_main_fails_closed(self):
        self.api.values['base'] = VALUES.replace(OLD, 'f' * 40)
        with self.assertRaises(ValueError):
            self.run_proposal()
        self.assertFalse(self.api.writes)

    def test_incomplete_mismatched_or_non_digest_receipt_is_rejected(self):
        variants = []
        missing = receipt(); del missing['frontend']; variants.append(missing)
        wrong = receipt(); wrong['frontend']['source_sha'] = OLD; variants.append(wrong)
        tagged = receipt(); tagged['frontend']['image'] = f'{REGISTRY}/frontend:latest'; variants.append(tagged)
        foreign = receipt(); foreign['frontend']['image'] = receipt()['frontend']['image'].replace('emr-example', 'other-project'); variants.append(foreign)
        extra = receipt(); extra['ai'] = extra['frontend']; variants.append(extra)
        for records in variants:
            with self.subTest(records=records), self.assertRaises(ValueError):
                self.run_proposal(records=records)
        self.assertFalse(self.api.writes)

    def test_same_revision_cannot_change_immutable_digests(self):
        self.api.values['base'] = VALUES.replace(OLD, NEW)
        with self.assertRaises(ValueError):
            self.run_proposal()
        self.assertFalse(self.api.writes)

    def test_new_run_same_source_reuses_pending_without_hiding_digest_conflict(self):
        self.run_proposal()
        self.api.writes.clear()
        self.assertEqual(self.run_proposal(run_id='101')['status'], 'pending')
        changed = receipt()
        changed['frontend']['image'] = changed['frontend']['image'].replace('a' * 64, 'f' * 64)
        with self.assertRaises(ValueError):
            self.run_proposal(run_id='102', records=changed)
        self.assertFalse(self.api.writes)

    def test_orphan_branch_is_not_rebased_after_main_moves(self):
        with patch.object(self.api, 'create_pull', side_effect=ValueError('API unavailable')):
            with self.assertRaises(ValueError):
                self.run_proposal()
        self.api.refs['main'] = 'base2'
        self.api.values['base2'] = VALUES + '# new main change\n'
        self.api.writes.clear()
        with self.assertRaisesRegex(ValueError, 'Main moved'):
            self.run_proposal()
        self.assertFalse(self.api.writes)

    def test_branch_race_stops_before_pr_creation(self):
        create_branch = self.api.create_branch
        def raced(*args):
            result = create_branch(*args)
            self.api.refs[args[0]] = 'human-commit'
            return result
        with patch.object(self.api, 'create_branch', side_effect=raced):
            with self.assertRaisesRegex(ValueError, 'branch moved'):
                self.run_proposal()
        self.assertEqual([kind for kind, _ in self.api.writes], ['branch'])

    def test_unsafe_yaml_and_missing_paths_fail_closed(self):
        for text in (VALUES + 'revision: ' + OLD, VALUES.replace('revision:', 'wrong:'),
                     VALUES.replace('appEnabled: false', 'appEnabled: &a false\ncopy: *a'),
                     VALUES + 'extra: {<<: {x: 1}}\n'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                propose.rewrite_values(text, receipt(), NEW)

    def test_json_form_yaml_supported_without_reformatting(self):
        text = json.dumps(yaml.safe_load(VALUES), indent=2)
        result = propose.rewrite_values(text, receipt(), NEW)
        self.assertEqual(json.loads(result)['revision'], NEW)


class GitHubAPITests(unittest.TestCase):
    def test_only_404_is_missing_auth_server_and_network_errors_fail_closed(self):
        api = propose.GitHub('fake-unit-test-token')
        for status in (404, 403, 500):
            error = urllib.error.HTTPError('https://api.github.com', status, 'test', {}, None)
            with patch.object(propose.urllib.request, 'urlopen', side_effect=error):
                if status == 404:
                    self.assertIsNone(api.ref('main'))
                else:
                    with self.assertRaises(ValueError):
                        api.ref('main')
        with patch.object(propose.urllib.request, 'urlopen', side_effect=urllib.error.URLError('offline')):
            with self.assertRaises(OSError):
                api.ref('main')

    def test_token_only_sent_to_selected_gitops_repo(self):
        api = propose.GitHub('fake-unit-test-token')
        response = Mock()
        response.__enter__ = Mock(return_value=io.BytesIO(b'{"object":{"sha":"test"}}'))
        response.__exit__ = Mock(return_value=False)
        with patch.object(propose.urllib.request, 'urlopen', return_value=response) as call:
            self.assertEqual(api.ref('main'), 'test')
            request = call.call_args.args[0]
            self.assertEqual(request.full_url, f'https://api.github.com/repos/{propose.GITOPS_REPO}/git/ref/heads/main')
            self.assertEqual(request.get_header('Authorization'), 'Bearer fake-unit-test-token')

    def test_all_pr_pages_including_closed_proposals_are_read(self):
        api = propose.GitHub('fake-unit-test-token')
        with patch.object(api, 'request', side_effect=[[{'number': i} for i in range(100)], [{'number': 100}]]) as call:
            self.assertEqual(len(api.pulls()), 101)
            self.assertIn('state=all', call.call_args_list[0].args[1])
            self.assertIn('page=2', call.call_args_list[1].args[1])

    def test_branch_creation_writes_only_one_values_path_and_never_updates_ref(self):
        api = propose.GitHub('fake-unit-test-token')
        responses = [{'tree': {'sha': 'oldtree'}}, {'sha': 'blob'}, {'sha': 'tree'},
                     {'sha': 'commit'}, {'object': {'sha': 'base'}}, {'ref': 'new'}]
        with patch.object(api, 'request', side_effect=responses) as call:
            self.assertEqual(api.create_branch('test', 'base', VALUES, 'message'), 'commit')
            tree_call = next(c for c in call.call_args_list if c.args[:2] == ('POST', 'git/trees'))
            self.assertEqual(tree_call.args[2]['tree'], [
                {'path': propose.VALUES_PATH, 'mode': '100644', 'type': 'blob', 'sha': 'blob'}])
            self.assertFalse(any(c.args[0] in ('PATCH', 'DELETE', 'PUT') for c in call.call_args_list))
            self.assertEqual(call.call_args_list[-1].args[2], {'ref': 'refs/heads/test', 'sha': 'commit'})

    def test_main_race_never_creates_branch_ref(self):
        api = propose.GitHub('fake-unit-test-token')
        responses = [{'tree': {'sha': 'oldtree'}}, {'sha': 'blob'}, {'sha': 'tree'},
                     {'sha': 'commit'}, {'object': {'sha': 'new-base'}}]
        with patch.object(api, 'request', side_effect=responses) as call:
            with self.assertRaisesRegex(ValueError, 'main moved'):
                api.create_branch('test', 'base', VALUES, 'message')
            self.assertFalse(any(c.args[:2] == ('POST', 'git/refs') for c in call.call_args_list))


if __name__ == '__main__':
    unittest.main()

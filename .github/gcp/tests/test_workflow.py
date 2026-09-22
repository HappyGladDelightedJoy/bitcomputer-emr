from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[3]


class WorkflowTests(unittest.TestCase):
    def test_gcp_publish_is_separate_from_aws_and_human_gated(self):
        raw = (ROOT / '.github/workflows/gcp-artifacts.yml').read_text(encoding='utf-8')
        workflow = yaml.load(raw, Loader=yaml.BaseLoader)
        job = workflow['jobs']['publish']
        self.assertEqual(job['needs'], 'verify')
        self.assertEqual(job['environment'], 'gcp-dr')
        for condition in ("github.event_name == 'workflow_dispatch'", "github.ref == 'refs/heads/main'", 'inputs.publish'):
            self.assertIn(condition, job['if'])
        self.assertEqual(job['permissions'], {'contents': 'read', 'id-token': 'write'})
        self.assertNotIn('aws-actions/', raw)
        self.assertNotIn('secrets.', str(job))
        self.assertNotIn('gh pr merge', raw)
        self.assertNotIn('kubectl', raw)
        self.assertEqual(workflow['on']['workflow_dispatch']['inputs']['publish']['default'], 'false')
        self.assertTrue(all('@' in s['uses'] and len(s['uses'].split('@')[1].split()[0]) == 40
                            for j in workflow['jobs'].values() for s in j['steps'] if 'uses' in s))

    def test_proposal_follows_successful_publish_with_selected_repo_app_token(self):
        raw = (ROOT / '.github/workflows/gcp-artifacts.yml').read_text(encoding='utf-8')
        workflow = yaml.load(raw, Loader=yaml.BaseLoader)
        job = workflow['jobs']['gitops-pr']
        self.assertEqual(job['needs'], 'publish')
        self.assertEqual(job['environment'], 'gcp-dr')
        self.assertEqual(job['permissions'], {'contents': 'read'})
        self.assertIn("needs.publish.result == 'success'", job['if'])
        self.assertIn("github.ref == 'refs/heads/main'", job['if'])
        token = next(s for s in job['steps'] if s.get('id') == 'app-token')
        self.assertEqual(token['uses'], 'actions/create-github-app-token@bcd2ba49218906704ab6c1aa796996da409d3eb1')
        self.assertEqual(token['with']['owner'], 'HappyGladDelightedJoy')
        self.assertEqual(token['with']['repositories'], 'bitcomputer-gitops')
        self.assertEqual(token['with']['permission-contents'], 'write')
        self.assertEqual(token['with']['permission-pull-requests'], 'write')
        checkout = next(s for s in job['steps'] if s.get('uses', '').startswith('actions/checkout@'))
        self.assertEqual(checkout['with']['fetch-depth'], '0')
        self.assertEqual(checkout['with']['persist-credentials'], 'false')
        self.assertNotIn('id-token', str(job))
        self.assertIn('exit 1', next(s for s in job['steps'] if s.get('id') == 'app-config')['run'])


if __name__ == '__main__':
    unittest.main()

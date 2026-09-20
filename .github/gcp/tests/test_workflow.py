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
        self.assertNotIn('secrets.', raw)
        self.assertNotIn('gh pr merge', raw)
        self.assertNotIn('kubectl', raw)
        self.assertEqual(workflow['on']['workflow_dispatch']['inputs']['publish']['default'], 'false')
        self.assertTrue(all('@' in s['uses'] and len(s['uses'].split('@')[1].split()[0]) == 40
                            for j in workflow['jobs'].values() for s in j['steps'] if 'uses' in s))


if __name__ == '__main__':
    unittest.main()

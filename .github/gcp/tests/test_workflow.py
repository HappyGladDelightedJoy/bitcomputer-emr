from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[3]


class WorkflowTests(unittest.TestCase):
    def test_scan_keeps_both_images_after_test_stack_and_build_cache_cleanup(self):
        workflow = yaml.load((ROOT / '.github/workflows/gcp-artifacts.yml').read_text(encoding='utf-8'), Loader=yaml.BaseLoader)
        steps = workflow['jobs']['verify']['steps']
        cleanup = next((i for i, s in enumerate(steps) if s.get('id') == 'scan-space'), None)
        self.assertIsNotNone(cleanup, 'Trivy 전에 테스트 스택과 빌드 캐시를 정리해야 합니다')
        build = next(i for i, s in enumerate(steps) if '--build --wait' in s.get('run', ''))
        scans = [(i, s) for i, s in enumerate(steps) if 'trivy-action@' in s.get('uses', '')]
        self.assertLess(build, cleanup)
        script = steps[cleanup]['run']
        self.assertIn('down -v', script)
        self.assertIn('docker builder prune', script)
        self.assertNotIn('--rmi', script)
        self.assertNotIn('docker system prune', script)
        self.assertEqual({s['with']['image-ref'] for _, s in scans},
                         {'bitcomputer-frontend:local', 'bitcomputer-spring-boot:local'})
        archive = next(i for i, s in enumerate(steps) if 'docker save ' in s.get('run', ''))
        for i, scan in scans:
            self.assertLess(cleanup, i)
            self.assertLess(i, archive)
            self.assertEqual(scan['with']['exit-code'], '1')
            self.assertEqual(scan['with']['severity'], 'CRITICAL')
            self.assertNotIn('continue-on-error', scan)

    def test_web_context_excludes_generated_dependencies_but_keeps_yarn_release(self):
        path = ROOT / 'apps/web/.dockerignore'
        self.assertTrue(path.is_file(), '테스트에서 설치한 node_modules가 Docker context에 포함됩니다')
        patterns = {line.strip() for line in path.read_text().splitlines() if line.strip() and not line.startswith('#')}
        self.assertTrue({'node_modules', '.next', 'coverage', '.yarn/cache', '.yarn/unplugged'} <= patterns)
        for required in ('package.json', 'yarn.lock', '.yarnrc.yml', '.yarn', '.yarn/releases', '*'):
            self.assertNotIn(required, patterns)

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

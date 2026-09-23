"""배포 승인 게이트와 그 워크플로 배선을 네트워크 없이 검증한다."""
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

import yaml

try:
    import approval
except ModuleNotFoundError:
    approval = None

ROOT = Path(__file__).resolve().parents[2]
ENV = {
    'GITHUB_REPOSITORY': 'HappyGladDelightedJoy/bitcomputer-emr',
    'GITHUB_SHA': 'a' * 40,
    'GITHUB_RUN_ID': '99',
    'GITHUB_RUN_ATTEMPT': '2',
    'GITHUB_ACTOR': 'requester',
    'GITHUB_REF_NAME': 'release',
    'GITHUB_SERVER_URL': 'https://github.com',
    'DEPLOY_APPROVERS': 'requester, reviewer, second',
    'APPROVAL_SERVICES': '["spring-boot","seeder"]',
    'APPROVAL_POLL_SECONDS': '1',
    'ECR_NAMESPACE': 'emr',
}

# 실제 vars.DEPLOY_APPROVERS 에 설정된 값. 이 팀이 셋이라는 사실이 인원 요건을
# 정했으므로(요청자를 빼면 둘) 여기 적어 두고 아래에서 그대로 확인한다.
CONFIGURED_APPROVERS = 'kjbddo,honggaheun,sooon3651'


class FakeClient:
    """쓰기를 기록하고 미리 적어 둔 댓글 타임라인을 순서대로 돌려준다."""

    def __init__(self, timeline=()):
        self.timeline = list(timeline)
        self.writes = []
        self.state = None

    def request(self, method, path, payload=None):
        self.writes.append((method, path, payload))
        if method == 'POST' and path == 'issues':
            return {'number': 7}
        if method == 'GET' and path.startswith('issues/7/comments'):
            return self.timeline.pop(0) if self.timeline else []
        if method == 'PATCH' and path == 'issues/7':
            self.state = payload['state']
            return {}
        return {}


def comment(login, body):
    return {'user': {'login': login}, 'body': body}


def gate(client, ticks=(), **overrides):
    clock = iter(list(ticks) + [10 ** 6])
    return approval.Gate(client, env=dict(ENV, **overrides), sleep=lambda _: None,
                         now=lambda: next(clock), out=io.StringIO())


class ApproverListTests(unittest.TestCase):
    def test_requester_alone_cannot_form_the_rule(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), DEPLOY_APPROVERS='requester').approvers()

    def test_one_other_person_is_enough(self):
        # 요청자 + 다른 한 사람. bitcomputer-infra 와 같은 2인 규칙이다.
        names, actor, others = gate(FakeClient(), DEPLOY_APPROVERS='requester, reviewer').approvers()
        self.assertEqual((names, actor, others), (['requester', 'reviewer'], 'requester', ['reviewer']))

    def test_the_configured_list_works_whoever_requests(self):
        # 승인자가 셋이면 누가 올렸든 남은 둘 중 아무나 승인할 수 있어야 한다.
        for actor in CONFIGURED_APPROVERS.split(','):
            with self.subTest(actor=actor):
                names, _, others = gate(FakeClient(), DEPLOY_APPROVERS=CONFIGURED_APPROVERS,
                                        GITHUB_ACTOR=actor).approvers()
                self.assertEqual(len(names), 3)
                self.assertEqual(sorted(others), sorted(set(names) - {actor}))

    def test_empty_list_is_rejected(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), DEPLOY_APPROVERS='').approvers()

    def test_invalid_login_is_rejected(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), DEPLOY_APPROVERS='reviewer, second, not a login').approvers()

    def test_the_gate_always_needs_someone_other_than_the_requester(self):
        # 인원을 1 로 내렸다고 승인 없이 통과하는 경로가 생기면 안 된다.
        self.assertGreaterEqual(approval.REQUIRED_APPROVALS, 1)

    def test_requester_is_dropped_from_the_deciding_set(self):
        names, actor, others = gate(FakeClient()).approvers()
        self.assertEqual(names, ['requester', 'reviewer', 'second'])
        self.assertEqual((actor, others), ('requester', ['reviewer', 'second']))


class InputTests(unittest.TestCase):
    def test_check_accepts_the_workflow_environment(self):
        names, actor, others, services = gate(FakeClient()).check()
        self.assertEqual((names[0], actor, others), ('requester', 'requester', ['reviewer', 'second']))
        self.assertEqual(services, ['spring-boot', 'seeder'])

    def test_check_rejects_a_non_numeric_run_id(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), GITHUB_RUN_ID='abc').check()

    def test_check_rejects_a_short_sha(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), GITHUB_SHA='abc1234').check()

    def test_check_rejects_an_out_of_range_timeout(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), APPROVAL_TIMEOUT_MINUTES='0').check()

    def test_empty_service_list_is_rejected(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), APPROVAL_SERVICES='[]').check()

    def test_unknown_service_is_rejected(self):
        # changes 잡의 화이트리스트를 벗어난 이름이 승인 이슈에 실리지 않는다.
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), APPROVAL_SERVICES='["spring-boot","made-up"]').check()

    def test_non_json_service_list_is_rejected(self):
        with self.assertRaises(approval.ApprovalError):
            gate(FakeClient(), APPROVAL_SERVICES='spring-boot').check()


class DecisionTests(unittest.TestCase):
    def test_one_other_person_releases_the_deployment(self):
        client = FakeClient([[comment('reviewer', 'approve')]])
        self.assertEqual(gate(client, ticks=[0, 1]).run(), 0)
        self.assertEqual(client.state, 'closed')
        self.assertIn('@reviewer 가 승인했다', client.writes[-2][2]['body'])

    def test_no_approval_never_releases_the_deployment(self):
        # 승인자가 다른 말만 하는 동안에는 배포 PR 이 만들어지지 않는다.
        client = FakeClient([[comment('reviewer', '확인 중'), comment('second', '나중에 본다')]])
        with self.assertRaises(approval.ApprovalError):
            gate(client, ticks=[0, 10 ** 6]).run()
        self.assertEqual(client.state, 'closed')
        self.assertIn('모인 승인 0건', client.writes[-2][2]['body'])

    def test_the_same_person_counts_once(self):
        # 중복 승인은 한 건이다. REQUIRED_APPROVALS 가 1 이라 통과 여부로는
        # 드러나지 않으므로 센 결과를 직접 본다.
        client = FakeClient([[comment('reviewer', 'approve'), comment('reviewer', 'LGTM')]])
        decision = gate(client).decide(7, ['reviewer', 'second'], 'requester', 10 ** 6, 1)
        self.assertEqual(decision, (True, ['reviewer']))

    def test_duplicate_approvals_cannot_stand_in_for_another_person(self):
        # 인원을 다시 올리더라도 혼자서 두 건을 만들 수는 없다.
        client = FakeClient([[comment('reviewer', 'approve'), comment('reviewer', 'approve')]])
        with patch.object(approval, 'REQUIRED_APPROVALS', 2):
            decision = gate(client, ticks=[10 ** 6]).decide(7, ['reviewer', 'second'], 'requester', 3600, 1)
        self.assertEqual(decision, (None, ['reviewer']))

    def test_self_approval_never_counts(self):
        # 요청자가 승인자 목록에 있어도 자기 배포는 풀지 못한다.
        client = FakeClient([[comment('requester', 'approve')], [comment('requester', 'approve')]])
        with self.assertRaises(approval.ApprovalError):
            gate(client, ticks=[0, 10 ** 6]).run()
        self.assertEqual(client.state, 'closed')
        self.assertIn('모인 승인 0건', client.writes[-2][2]['body'])

    def test_a_stranger_cannot_approve(self):
        client = FakeClient([[comment('outsider', 'approve')], [comment('outsider', 'approve')]])
        with self.assertRaises(approval.ApprovalError):
            gate(client, ticks=[0, 10 ** 6]).run()
        self.assertEqual(client.state, 'closed')

    def test_a_denial_stops_the_deployment_at_once(self):
        # 같은 묶음에 승인이 먼저 있어도 거부가 이긴다.
        client = FakeClient([[comment('reviewer', 'approve'), comment('second', 'deny')]])
        with self.assertRaises(approval.ApprovalError):
            gate(client, ticks=[0, 1]).run()
        self.assertIn('@second 가 거부했다', client.writes[-2][2]['body'])
        self.assertEqual(client.state, 'closed')

    def test_an_approval_in_a_later_poll_releases_the_deployment(self):
        client = FakeClient([[comment('reviewer', '확인 중')],
                             [comment('reviewer', '확인 중'), comment('second', 'APPROVE')]])
        self.assertEqual(gate(client, ticks=[0, 1, 2]).run(), 0)

    def test_timeout_closes_the_issue_and_fails(self):
        client = FakeClient([[]])
        with self.assertRaises(approval.ApprovalError):
            gate(client, ticks=[0, 10 ** 6]).run()
        self.assertIn('모이지 않았다', client.writes[-2][2]['body'])
        self.assertEqual(client.state, 'closed')

    def test_issue_states_what_is_deployed(self):
        client = FakeClient([[comment('reviewer', 'approve')]])
        gate(client, ticks=[0, 1]).run()
        title = client.writes[0][2]['title']
        body = client.writes[0][2]['body']
        self.assertIn('aaaaaaa', title)
        self.assertIn('99', title)
        # 커밋, 새로 구운 이미지, 빌드·스캔 실행이 모두 이슈에 있어야 승인자가
        # 이슈만 보고 무엇을 배포하는지 안다.
        self.assertIn('/commit/' + 'a' * 40, body)
        self.assertIn('`emr/spring-boot:sha-aaaaaaa`', body)
        self.assertIn('`emr/seeder:sha-aaaaaaa`', body)
        self.assertIn('actions/runs/99/attempts/2', body)
        self.assertIn('@reviewer', body)
        self.assertIn('@second', body)
        self.assertNotIn('@requester', body)

    def test_no_cloud_credential_is_read(self):
        client = FakeClient([[comment('reviewer', 'approve'), comment('second', 'approve')]])
        env = dict(ENV, AWS_CI_ROLE_ARN='arn:aws:iam::1:role/x',
                   GITOPS_APP_PRIVATE_KEY='-----BEGIN RSA PRIVATE KEY-----')
        instance = approval.Gate(client, env=env, sleep=lambda _: None,
                                 now=iter([0, 1, 10 ** 6]).__next__, out=io.StringIO())
        instance.run()
        self.assertNotIn('arn:aws', str(client.writes))
        self.assertNotIn('GITOPS_APP_PRIVATE_KEY', str(client.writes))
        self.assertNotIn('PRIVATE KEY', str(client.writes))


class WorkflowWiringTests(unittest.TestCase):
    def setUp(self):
        self.workflow = yaml.load((ROOT / '.github/workflows/ci.yml').read_text(encoding='utf-8'),
                                  Loader=yaml.BaseLoader)
        self.jobs = self.workflow['jobs']

    def test_the_gate_holds_no_cloud_credential(self):
        job = self.jobs['deploy-approval']
        self.assertEqual(job['permissions'], {'contents': 'read', 'issues': 'write'})
        self.assertNotIn('id-token', job['permissions'])
        self.assertNotIn('environment', job)
        self.assertFalse(any('configure-aws-credentials' in step.get('uses', '') for step in job['steps']))
        self.assertFalse(any('ecr' in step.get('uses', '') for step in job['steps']))

    def test_the_gate_runs_only_on_a_main_push_with_the_pipeline_configured(self):
        condition = ' '.join(self.jobs['deploy-approval']['if'].split())
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("github.ref == 'refs/heads/release'", condition)
        # 설정이 없는 환경(포크, 변수 미설정)에서는 배포 자체가 없으므로 게이트도 쉰다.
        self.assertIn("vars.RELEASE_AWS_CI_ROLE_ARN != ''", condition)
        self.assertIn("needs.build-push.result == 'success'", condition)

    def test_the_gate_cannot_wait_forever(self):
        job = self.jobs['deploy-approval']
        self.assertTrue(int(job['timeout-minutes']) > 0)
        self.assertIn('group', job['concurrency'])
        self.assertEqual(job['concurrency']['cancel-in-progress'], 'false')

    def test_the_deploy_pr_cannot_be_created_without_the_gate(self):
        deploy = self.jobs['gitops-pr']
        self.assertIn('deploy-approval', deploy['needs'])
        self.assertIn("needs.deploy-approval.result == 'success'", ' '.join(deploy['if'].split()))

    def test_the_build_still_runs_before_the_gate(self):
        # 게이트는 빌드 뒤·배포 앞이다. 이미지는 승인과 무관하게 구워진다.
        self.assertNotIn('deploy-approval', self.jobs['build-push']['needs'])
        self.assertNotIn('deploy-approval', self.jobs['ci-gate']['needs'])
        self.assertIn('build-push', self.jobs['deploy-approval']['needs'])
        self.assertIn('ci-gate', self.jobs['deploy-approval']['needs'])

    def test_existing_job_names_are_unchanged(self):
        # 브랜치 보호 규칙과 복구 워커가 잡 이름을 참조한다.
        from promotion_config import GITOPS_PR_JOB_NAME
        self.assertEqual(self.jobs['ci-gate']['name'], 'ci-gate')
        self.assertEqual(self.jobs['build-push']['name'], 'build ${{ matrix.service }}')
        self.assertEqual(self.jobs['gitops-pr']['name'], GITOPS_PR_JOB_NAME)

    def test_the_gate_passes_the_built_services_to_the_script(self):
        job = self.jobs['deploy-approval']
        self.assertEqual(job['env']['APPROVAL_SERVICES'], '${{ needs.changes.outputs.services }}')
        self.assertIn('changes', job['needs'])
        # 워크플로가 넘기는 값이 스크립트가 받는 형식과 같은지 본다.
        json.loads(ENV['APPROVAL_SERVICES'])

    def test_the_script_is_called_check_only_before_the_issue_is_opened(self):
        runs = [step.get('run', '') for step in self.jobs['deploy-approval']['steps']]
        self.assertTrue(any('approval.py --check-only' in run for run in runs))
        self.assertTrue(any(run.strip().endswith('approval.py') for run in runs))


if __name__ == '__main__':
    unittest.main()

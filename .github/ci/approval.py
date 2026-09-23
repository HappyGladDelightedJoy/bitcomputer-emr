#!/usr/bin/env python3
"""배포 PR 을 만들기 전에 이슈 댓글로 받는 2인 승인 게이트(요청자 + 다른 한 사람).

`HappyGladDelightedJoy/bitcomputer-infra` 의 `scripts/approval.py` 복사본이다.
원본을 고치지 않고 여기로 가져왔고, 승인·거부 키워드와 요청자 자기승인 차단은
두 저장소가 같아야 하므로 그대로 둔다 - 팀이 저장소마다 다른 단어를 외우게 하지
않는다. 바뀐 것은 판단 근거(테라폼 plan -> 이 실행이 새로 구운 이미지 목록)와
문구, 그리고 환경변수 이름뿐이다.

GitHub Environment 의 required reviewers 가 정석이지만 **비공개 저장소에서
deployment protection rule 은 유료 플랜을 요구한다.** 그 규칙 없이 같은 2인
규칙을 세우고, 결정을 이슈에 남겨 감사 기록으로 쓴다.

이 스크립트를 돌리는 잡은 **클라우드 자격증명을 갖지 않는다.** 승인자는 이슈에
링크된 실행을 열어 빌드·스캔 결과를 직접 읽는다. 승인은 배포 PR 생성까지만
풀어 주며, 그 PR 은 사람이 다시 병합해야 한다.
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from promotion_config import SERVICES

API = 'https://api.github.com'
APPROVE = {'approve', 'approved', 'lgtm'}
DENY = {'deny', 'denied', 'reject', 'rejected'}
LOGIN = re.compile(r'[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?$')

# 요청자를 뺀 승인 몇 건이 모여야 배포 PR 이 만들어지는가. bitcomputer-infra 와
# 같은 1 이다 - 커밋을 올린 사람과 승인한 사람, 둘이 본다. 승인자가 셋뿐인 팀에서
# 2 로 올리면 요청자를 빼고 둘이 남아 운영이 뻑뻑해진다(2026-09-21 사용자 결정).
# 한 사람이 `approve` 를 두 번 적어도 한 건으로 센다(decide 가 로그인으로 중복을
# 제거하므로, 이 값을 올려도 혼자서는 통과하지 못한다).
REQUIRED_APPROVALS = 1


class ApprovalError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise ApprovalError(message)


class Client:
    """유일한 네트워크 경계. 테스트는 이것만 바꿔 실제 판단 로직을 그대로 돌린다."""

    def __init__(self, repository, token):
        self.repository = repository
        self.token = token

    def request(self, method, path, payload=None):
        body = None if payload is None else json.dumps(payload).encode()
        request = urllib.request.Request(f'{API}/repos/{self.repository}/{path}', data=body, method=method)
        request.add_header('Authorization', f'Bearer {self.token}')
        request.add_header('Accept', 'application/vnd.github+json')
        request.add_header('X-GitHub-Api-Version', '2022-11-28')
        if body is not None:
            request.add_header('Content-Type', 'application/json')
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.loads(response.read().decode() or 'null')
        except urllib.error.HTTPError as error:
            # 응답 본문이 요청을 그대로 되비칠 수 있다. 상태 코드만 남긴다.
            raise ApprovalError(f'GitHub API {method} {path} 실패: {error.code}') from None


class Gate:
    def __init__(self, client, env=None, sleep=time.sleep, now=time.monotonic, out=sys.stdout):
        self.client = client
        self.env = dict(os.environ if env is None else env)
        self.sleep = sleep
        self.now = now
        self.out = out

    def setting(self, key, default=''):
        return (self.env.get(key) or default).strip()

    def approvers(self):
        names = [name.strip() for name in self.setting('DEPLOY_APPROVERS').split(',') if name.strip()]
        require(names, 'vars.DEPLOY_APPROVERS 에 배포를 승인할 수 있는 로그인을 설정한다.')
        for name in names:
            require(LOGIN.fullmatch(name), f'승인자 로그인 형식이 아니다: {name}')
        actor = self.setting('GITHUB_ACTOR')
        require(actor, 'GITHUB_ACTOR 가 없다.')
        others = [name for name in names if name.lower() != actor.lower()]
        require(len(others) >= REQUIRED_APPROVALS,
                f'요청자를 뺀 승인자가 {len(others)}명이다. 배포에는 요청자가 아닌 '
                f'{REQUIRED_APPROVALS}명의 승인이 필요하므로 vars.DEPLOY_APPROVERS 를 늘린다.')
        return names, actor, others

    def minutes(self, key, default):
        raw = self.setting(key) or str(default)
        require(raw.isdigit() and 0 < int(raw) <= 24 * 60, f'{key} 는 1 에서 1440 사이의 분이어야 한다.')
        return int(raw)

    def seconds(self, key, default):
        raw = self.setting(key) or str(default)
        require(raw.isdigit() and 0 < int(raw) <= 300, f'{key} 는 1 에서 300 사이의 초여야 한다.')
        return int(raw)

    def services(self):
        """이 실행이 새로 구운 서비스 목록. changes 잡의 판정을 그대로 받는다."""
        raw = self.setting('APPROVAL_SERVICES')
        require(raw, 'APPROVAL_SERVICES 가 비어 있다. changes 잡의 services 출력을 넘긴다.')
        try:
            parsed = json.loads(raw)
        except ValueError:
            raise ApprovalError('APPROVAL_SERVICES 가 JSON 배열이 아니다.') from None
        require(isinstance(parsed, list) and parsed, '새로 빌드된 서비스가 없다.')
        unknown = [str(name) for name in parsed if name not in SERVICES]
        require(not unknown, f'알 수 없는 서비스가 섞였다: {", ".join(unknown)}')
        return parsed

    def check(self):
        require(re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', self.setting('GITHUB_REPOSITORY') or ''),
                'GITHUB_REPOSITORY 가 없다.')
        require(re.fullmatch(r'[0-9a-f]{40}', self.setting('GITHUB_SHA') or ''), 'GITHUB_SHA 가 없다.')
        require(self.setting('GITHUB_RUN_ID').isdigit() and self.setting('GITHUB_RUN_ATTEMPT', '1').isdigit(),
                '빌드 실행 ID 와 시도 번호는 숫자여야 한다.')
        services = self.services()
        names, actor, others = self.approvers()
        self.minutes('APPROVAL_TIMEOUT_MINUTES', 60)
        self.seconds('APPROVAL_POLL_SECONDS', 15)
        return names, actor, others, services

    def images(self, services):
        namespace = self.setting('ECR_NAMESPACE', 'emr')
        tag = f'sha-{self.setting("GITHUB_SHA")[:7]}'
        return [f'`{namespace}/{name}:{tag}`' for name in services]

    def body(self, others, services):
        server = self.setting('GITHUB_SERVER_URL', 'https://github.com')
        repository = self.setting('GITHUB_REPOSITORY')
        sha = self.setting('GITHUB_SHA')
        run_id = self.setting('GITHUB_RUN_ID')
        attempt = self.setting('GITHUB_RUN_ATTEMPT', '1')
        build = f'{server}/{repository}/actions/runs/{run_id}/attempts/{attempt}'
        listed = ', '.join(f'@{name}' for name in others)
        return (
            f'`{self.setting("GITHUB_ACTOR")}` 가 올린 main 커밋을 배포하려 한다.\n\n'
            f'| | |\n|---|---|\n'
            f'| 커밋 | [`{sha[:7]}`]({server}/{repository}/commit/{sha}) (`{sha}`) |\n'
            f'| 브랜치 | `{self.setting("GITHUB_REF_NAME", "main")}` |\n'
            f'| 새로 구운 이미지 | {", ".join(self.images(services))} |\n'
            f'| 빌드·스캔 실행 | [실행 {run_id} 시도 {attempt}]({build}) |\n\n'
            '위 실행에서 이미지 빌드·취약점 스캔·ECR 게시가 이미 끝났다. 그 실행의 로그가 '
            '무엇을 배포하는지 전부 말해 준다. 승인은 **GitOps 배포 PR 생성까지만** 풀어 '
            '주며, 그 PR 은 사람이 다시 병합해야 실제로 배포된다.\n\n'
            f'{listed}: 승인하려면 `approve`, 막으려면 `deny` 라고만 댓글을 단다. '
            f'요청자를 뺀 {REQUIRED_APPROVALS}명의 승인이 모이면 배포 PR 이 만들어지고, '
            '한 명이라도 거부하면 즉시 멈춘다. **요청자 본인은 자기 배포를 승인할 수 없다.**'
        )

    def decide(self, number, others, actor, deadline, poll):
        """거부는 즉시, 승인은 요청자가 아닌 서로 다른 로그인 REQUIRED_APPROVALS 개가 모일 때."""
        allowed = {name.lower() for name in others}
        approvals = []
        seen = 0
        while True:
            comments = self.client.request('GET', f'issues/{number}/comments?per_page=100')
            for comment in comments[seen:]:
                login = ((comment.get('user') or {}).get('login') or '')
                word = (comment.get('body') or '').strip().lower()
                if login.lower() == actor.lower() and word in APPROVE:
                    print(f'요청자 본인의 승인은 세지 않는다: {login}.', file=self.out)
                    continue
                if login.lower() not in allowed:
                    continue
                if word in DENY:
                    return False, [login]
                if word in APPROVE and login.lower() not in {name.lower() for name in approvals}:
                    approvals.append(login)
            if len(approvals) >= REQUIRED_APPROVALS:
                return True, approvals
            seen = len(comments)
            if self.now() >= deadline:
                return None, approvals
            self.sleep(poll)

    def close(self, number, message):
        self.client.request('POST', f'issues/{number}/comments', {'body': message})
        self.client.request('PATCH', f'issues/{number}', {'state': 'closed'})

    def run(self):
        names, actor, others, services = self.check()
        timeout = self.minutes('APPROVAL_TIMEOUT_MINUTES', 60)
        poll = self.seconds('APPROVAL_POLL_SECONDS', 15)
        sha = self.setting('GITHUB_SHA')
        issue = self.client.request('POST', 'issues', {
            'title': f'배포 승인: {self.setting("GITHUB_REF_NAME", "release")} {sha[:7]} (실행 {self.setting("GITHUB_RUN_ID")})',
            'body': self.body(others, services),
        })
        number = issue.get('number')
        require(isinstance(number, int), '승인 이슈가 만들어지지 않았다.')
        print(f'이슈 #{number} 에서 최대 {timeout}분 동안 승인 {REQUIRED_APPROVALS}건을 기다린다. '
              f'승인자: {", ".join(names)}', file=self.out)
        approved, who = self.decide(number, others, actor, self.now() + timeout * 60, poll)
        listed = ', '.join(f'@{name}' for name in who)
        if approved:
            self.close(number, f'{listed} 가 승인했다. GitOps 배포 PR 생성을 계속한다.')
            print(f'승인됨: {", ".join(who)}.', file=self.out)
            return 0
        if approved is False:
            self.close(number, f'{listed} 가 거부했다. 배포 PR 을 만들지 않는다.')
            raise ApprovalError(f'배포가 거부되었다: {", ".join(who)}.')
        self.close(number, f'{timeout}분 안에 승인 {REQUIRED_APPROVALS}건이 모이지 않았다 '
                           f'(모인 승인 {len(who)}건). 배포 PR 을 만들지 않는다.')
        raise ApprovalError(f'{timeout}분 안에 승인 {REQUIRED_APPROVALS}건이 모이지 않았다.')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check-only', action='store_true',
                        help='이슈를 열지 않고 입력과 승인자 목록만 검증한다.')
    args = parser.parse_args(argv)
    token = os.environ.get('GITHUB_TOKEN', '')
    gate = Gate(Client(os.environ.get('GITHUB_REPOSITORY', ''), token))
    try:
        if args.check_only:
            require(token, 'GITHUB_TOKEN 이 없다.')
            gate.check()
            print('승인 입력과 승인자 목록이 유효하다.')
            return 0
        return gate.run()
    except ApprovalError as error:
        print(f'::error::{error}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())

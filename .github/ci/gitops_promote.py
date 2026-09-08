#!/usr/bin/env python3
"""검증된 EMR 이미지로 수동 병합용 GitOps PR 하나를 누적 갱신한다."""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from promotion_decisions import Decisions

APP_REPO = 'HappyGladDelightedJoy/bitcomputer-emr'
GITOPS_REPO = 'HappyGladDelightedJoy/bitcomputer-gitops'
BRANCH = 'automation/emr-prod-images'
VALUES_PATH = 'envs/prod/values.yaml'
BODY_START = '<!-- emr-prod-images:start -->'
BODY_END = '<!-- emr-prod-images:end -->'
MARKER = 'EMR-Prod-Promotion: v1'
SHA = re.compile(r'[0-9a-f]{40}')
TAG = re.compile(r'sha-([0-9a-f]{7})')
DIGEST = re.compile(r'sha256:[0-9a-f]{64}')
PATHS = {
    'spring-boot': [('apps', 'spring-boot', 'image', 'tag')],
    'frontend': [('apps', 'frontend', 'image', 'tag')],
    'prescription': [('apps', 'prescription-api', 'image', 'tag'),
                     ('apps', 'certificate-api', 'image', 'tag')],
    'llm-gateway': [('apps', 'llm-gateway', 'image', 'tag')],
    'validation-agent': [('apps', 'validation-agent', 'image', 'tag')],
    'xraygraph': [('apps', 'xraygraph', 'image', 'tag')],
    'flask-radiology': [('apps', 'flask-radiology', 'image', 'tag')],
    'seeder': [('seed', 'data', 'image', 'tag')],
}


def ensure(condition, message):
    if not condition:
        raise ValueError(message)


def managed_branch(branch):
    return isinstance(branch, str) and re.fullmatch(re.escape(BRANCH) + r'(?:-[1-9][0-9]*)?', branch) is not None


def validate_receipts(items, expected, source_sha, run_id, registry):
    ensure(SHA.fullmatch(source_sha) and str(run_id).isdigit(), '잘못된 실행 식별자')
    ensure(re.fullmatch(r'\d{12}\.dkr\.ecr\.ap-northeast-2\.amazonaws\.com', registry), '잘못된 ECR 주소')
    ensure(isinstance(expected, list) and expected and len(set(expected)) == len(expected)
           and set(expected) <= PATHS.keys(), '잘못된 빌드 대상 목록')
    records = {}
    for item in items:
        service = item.get('service')
        ensure(service in expected and service not in records, '중복되거나 예상하지 않은 게시 증거')
        ensure(item.get('schema') == 1 and item.get('repository') == APP_REPO
               and item.get('source_sha') == source_sha and item.get('run_id') == str(run_id),
               '다른 커밋 또는 실행의 게시 증거')
        ensure(item.get('image') == f'{registry}/emr/{service}:sha-{source_sha[:7]}'
               and DIGEST.fullmatch(item.get('digest', '')), '잘못된 이미지 또는 digest 게시 증거')
        records[service] = item
    ensure(set(records) == set(expected), '일부 이미지의 게시 증거가 없습니다. PR을 갱신하지 않습니다.')
    return records


def value_nodes(text):
    # PyYAML은 promote/test 잡에만 설치한다. record 명령은 표준 라이브러리만 쓴다.
    import yaml
    root = yaml.compose(text, Loader=yaml.SafeLoader)
    seen = set()
    image_paths = set()

    def check(node, path=()):
        ensure(id(node) not in seen, 'YAML alias는 자동 갱신에서 지원하지 않습니다.')
        seen.add(id(node))
        if isinstance(node, yaml.MappingNode):
            keys = [key.value for key, _ in node.value]
            ensure(len(keys) == len(set(keys)), 'YAML 중복 키가 있습니다.')
            ensure('<<' not in keys, 'YAML merge key는 자동 갱신에서 지원하지 않습니다.')
            for key, child in node.value:
                child_path = path + (key.value,)
                if key.value == 'image' and isinstance(child, yaml.MappingNode) and path[:1] in (('apps',), ('seed',)):
                    image_paths.add(child_path + ('tag',))
                check(child, child_path)
        elif isinstance(node, yaml.SequenceNode):
            for index, child in enumerate(node.value):
                check(child, path + (str(index),))

    check(root)
    expected = {path for paths in PATHS.values() for path in paths}
    ensure(image_paths == expected, '이미지 태그 등록 목록과 values가 다릅니다: '
           + ', '.join('.'.join(path) for path in sorted(image_paths ^ expected)))
    found = {}
    for service, paths in PATHS.items():
        found[service] = []
        for path in paths:
            node = root
            for key in path:
                ensure(isinstance(node, yaml.MappingNode), f'values 구조 확인 필요: {".".join(path)}')
                node = dict((k.value, v) for k, v in node.value).get(key)
            ensure(isinstance(node, yaml.ScalarNode) and TAG.fullmatch(node.value),
                   f'이미지 태그 확인 필요: {".".join(path)}')
            found[service].append(node)
        ensure(len({node.value for node in found[service]}) == 1,
               f'공유 이미지 태그가 다릅니다: {service}')
    return found


def rewrite_values(text, tags):
    nodes = value_nodes(text)
    replacements = [(node.start_mark.index, node.end_mark.index, json.dumps(tag))
                    for service, tag in tags.items() for node in nodes[service]]
    for start, end, value in sorted(replacements, reverse=True):
        text = text[:start] + value + text[end:]
    return text


def read_tags(text):
    return {service: nodes[0].value for service, nodes in value_nodes(text).items()}


def newer_sha(left, right, history):
    left, right = history.resolve(left), history.resolve(right)
    if history.ancestor(left, right):
        return right
    ensure(history.ancestor(right, left), 'EMR 커밋 이력이 분기되었습니다. 사람이 확인해야 합니다.')
    return left


def plan_update(state, records, source_sha, history):
    base = read_tags(state['base_values'])
    desired = dict(base)
    pr = state['pr']
    if any(history.ancestor(source_sha, barrier) for barrier in state.get('retired_sources', [])):
        return {'status': 'rejected', 'changed': {}}
    pending = state['head_sha'] and (pr is None or pr['state'] == 'open')
    if pr and pr['state'] == 'closed' and not pr['merged_at']:
        if any(history.ancestor(source_sha, barrier)
               for barrier in state.get('rejected_sources', [state['head_source']])):
            return {'status': 'rejected', 'changed': {}}
    merged_tail = state.get('merged_values')
    if merged_tail:
        # 사람의 Merge 직후 branch 갱신이 도착했으면 실제 merge 결과에
        # 포함되지 않은 서비스만 다음 PR로 넘긴다. 과거 수동 롤백은 되살리지 않는다.
        ancestor = read_tags(merged_tail)
        proposed = read_tags(state['head_values'])
        for service, tag in proposed.items():
            proposed[service] = 'sha-' + newer_sha(ancestor[service][4:], tag[4:], history)[:7]
        pending = any(proposed[name] != ancestor[name] for name in PATHS)
    high_water = source_sha
    if pending:
        if not merged_tail:
            ancestor = read_tags(state['ancestor_values'])
            proposed = read_tags(state['head_values'])
        # YAML dump로 전체 파일을 다시 쓰지 않는다. 주석·인프라 설정도 보호한다.
        neutral = {name: 'sha-0000000' for name in PATHS}
        ensure(rewrite_values(state['ancestor_values'], neutral) == rewrite_values(state['head_values'], neutral),
               '대기 PR에 이미지 태그 외 변경이 있습니다. 사람이 확인해야 합니다.')
        for service, tag in proposed.items():
            if tag in state.get('omitted_tags', {}).get(service, set()):
                continue
            if tag == ancestor[service]:
                continue
            ensure(base[service] in (ancestor[service], tag),
                   f'main과 대기 PR에서 {service} 태그가 동시에 변경되었습니다.')
            desired[service] = tag
        high_water = newer_sha(state['head_source'], source_sha, history)
    for service in records:
        previous = TAG.fullmatch(desired[service]).group(1)
        desired[service] = 'sha-' + newer_sha(previous, source_sha, history)[:7]
    changed = {name: (base[name], tag) for name, tag in desired.items() if base[name] != tag}
    values = rewrite_values(state['base_values'], {name: pair[1] for name, pair in changed.items()})
    # main과 같아져도 열린 PR의 폐기 태그는 실제 브랜치에서 제거해야 한다.
    # 열린 PR이 없으면 내용 없는 새 PR을 만들지 않는다.
    cleanup = pr and pr['state'] == 'open' and state['head_values'] != values
    return dict(status='update' if changed or cleanup else 'noop', changed=changed, values=values,
                source_sha=high_water,
                proposal_id=state['head_proposal_id'] if pending and not merged_tail else uuid.uuid4().hex)


def pr_body(plan, digests, run_id, original=''):
    rows = ['| 이미지 | 현재 prod | 제안 태그 | ECR digest |', '| --- | --- | --- | --- |']
    for service, (old, new) in sorted(plan['changed'].items()):
        rows.append(f'| {service} | `{old}` | `{new}` | `{digests[service]}` |')
    if not plan['changed']:
        rows = ['운영 결정과 최신 main을 반영하여 현재 배포할 이미지 변경이 없습니다. PR은 사람이 닫을 수 있습니다.']
    block = '\n'.join([
        BODY_START,
        f'<!-- EMR-Proposal: {plan["proposal_id"]} -->',
        f'<!-- EMR-Source: {plan["source_sha"]} -->',
        'EMR CI가 게시한 이미지의 prod 배포 제안입니다. **사람이 검토하고 Merge해야 배포됩니다.**', '',
        '열린 PR에 이전 실행의 미병합 이미지 변경도 누적합니다. 새 커밋이 추가되면 최신 diff와 GitOps 검사를 다시 확인하세요.', '',
        f'- 이번 검증 실행: https://github.com/{APP_REPO}/actions/runs/{run_id}',
        f'- 누적 EMR 기준 커밋: https://github.com/{APP_REPO}/commit/{plan["source_sha"]}', '',
        *rows, '',
        '`prescription`은 prescription-api와 certificate-api에 함께 적용됩니다. `seeder`는 seed.data에 적용됩니다.',
        BODY_END])
    if original:
        ensure(original.count(BODY_START) == 1 and original.count(BODY_END) == 1,
               '자동 생성한 PR 본문을 식별할 수 없습니다.')
        start, end = original.index(BODY_START), original.index(BODY_END) + len(BODY_END)
        ensure(start < end, 'PR 본문 구역 순서가 잘못되었습니다.')
        return original[:start] + block + original[end:]
    return block


class GitHistory:
    def resolve(self, value):
        ensure(re.fullmatch(r'[0-9a-f]{7}|[0-9a-f]{40}', value), '잘못된 EMR 커밋')
        result = subprocess.run(['git', 'rev-parse', '--verify', value + '^{commit}'],
                                capture_output=True, text=True, encoding='utf-8', errors='replace')
        ensure(result.returncode == 0 and SHA.fullmatch(result.stdout.strip()),
               f'EMR 커밋을 유일하게 확인할 수 없습니다: {value}')
        return result.stdout.strip()

    def ancestor(self, older, newer):
        result = subprocess.run(['git', 'merge-base', '--is-ancestor', older, newer], capture_output=True)
        ensure(result.returncode in (0, 1), 'EMR 커밋 이력 확인 실패')
        return result.returncode == 0


def ecr_digest(service, tag):
    ensure(service in PATHS and TAG.fullmatch(tag), 'ECR 조회 대상이 잘못되었습니다.')
    result = subprocess.run(['aws', 'ecr', 'describe-images', '--repository-name', f'emr/{service}',
                             '--image-ids', f'imageTag={tag}', '--region', 'ap-northeast-2',
                             '--query', 'imageDetails[0].imageDigest', '--output', 'text'],
                            capture_output=True, text=True)
    ensure(result.returncode == 0 and DIGEST.fullmatch(result.stdout.strip()),
           f'ECR 이미지를 확인할 수 없습니다: {service}:{tag}')
    return result.stdout.strip()


class GitHub:
    def __init__(self, token, run_id=None, decisions=None, check_policy=None):
        ensure(bool(token), 'GITOPS_TOKEN이 없습니다. GitOps PR을 만들 수 없습니다.')
        self.token = token
        self.run_id = run_id
        self.decisions = decisions or Decisions()
        self.check_policy = check_policy

    def request(self, method, path, data=None, missing=False):
        if method != 'GET':
            allowed = (method, path) in {
                ('POST', 'git/trees'), ('POST', 'git/commits'), ('POST', 'git/refs'),
                ('POST', 'pulls')}
            allowed = allowed or (method == 'PATCH' and path.startswith('git/refs/heads/')
                                  and managed_branch(path.removeprefix('git/refs/heads/')))
            ensure(allowed or (method == 'PATCH' and re.fullmatch(r'pulls/\d+', path)),
                   '허용하지 않은 GitHub 쓰기 요청')
            if path == 'git/refs':
                ensure(managed_branch(data['ref'].removeprefix('refs/heads/')), '배포 PR 브랜치에만 쓸 수 있습니다.')
            if method == 'PATCH' and path.startswith('git/refs/'):
                ensure(data.get('force') is False, '강제 갱신은 허용하지 않습니다.')
            if method == 'PATCH' and path.startswith('pulls/'):
                ensure(set(data) <= {'body'}, 'PR 본문만 자동 갱신할 수 있습니다.')
        request = urllib.request.Request(
            f'https://api.github.com/repos/{GITOPS_REPO}/{path}',
            data=None if data is None else json.dumps(data).encode('utf-8'), method=method,
            headers={'Authorization': f'Bearer {self.token}', 'Accept': 'application/vnd.github+json',
                     'Content-Type': 'application/json', 'X-GitHub-Api-Version': '2022-11-28'})
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            if missing and error.code == 404:
                return None
            raise ValueError(f'GitHub {method} {path.split("?")[0]} 실패 (HTTP {error.code}). '
                             '권한 또는 동시 변경을 확인하고 실패한 잡만 재실행하세요.') from None

    def ref(self, branch):
        result = self.request('GET', f'git/ref/heads/{branch}', missing=True)
        return result['object']['sha'] if result else None

    def pulls(self, state):
        found = []
        for page in range(1, 101):
            query = urllib.parse.urlencode(dict(state=state, base='main', sort='created', direction='desc',
                                                per_page=100, page=page))
            items = self.request('GET', 'pulls?' + query)
            found.extend(pr for pr in items if managed_branch(pr.get('head', {}).get('ref'))
                         and (pr.get('head', {}).get('repo') or {}).get('full_name') == GITOPS_REPO)
            if len(items) < 100:
                return found
        raise ValueError('전체 자동 배포 PR 목록을 확인하지 못했습니다.')

    def values(self, sha):
        data = self.request('GET', f'contents/{VALUES_PATH}?ref={sha}')
        ensure(data.get('type') == 'file' and data.get('encoding') == 'base64', 'prod values 파일 확인 실패')
        return base64.b64decode(data['content']).decode('utf-8')

    @staticmethod
    def metadata(text):
        sources = re.findall(r'EMR-Source: ([0-9a-f]{40})(?:\s|$)', text)
        proposals = re.findall(r'EMR-Proposal: ([0-9a-f]{32})(?:\s|$)', text)
        ensure(len(sources) == len(proposals) == 1, '자동 배포 제안의 식별 기록을 확인할 수 없습니다.')
        return sources[0], proposals[0]

    def snapshot(self):
        base_sha = self.ref('main')
        ensure(base_sha, 'GitOps main을 읽을 수 없습니다.')
        base_commit = self.request('GET', f'git/commits/{base_sha}')
        opened = [pr for pr in self.pulls('open') if not self.decisions.retired(pr)]
        ensure(len(opened) <= 1, '같은 배포 브랜치의 열린 PR이 여러 개입니다.')
        previous = opened or [pr for pr in self.pulls('all') if not self.decisions.retired(pr)]
        pr = self.request('GET', f'pulls/{previous[0]["number"]}') if previous else None
        fresh = BRANCH + '-' + str(self.run_id) if self.run_id else BRANCH
        source_branch = pr['head']['ref'] if pr else fresh
        write_branch = source_branch if opened else fresh
        write_head = self.ref(write_branch)
        # 같은 실행에서 branch 생성 후 PR 생성만 실패했다면 그 branch를 그대로 복구한다.
        if not opened and write_head and write_branch != source_branch:
            source_branch = write_branch
        head_sha = self.ref(source_branch) if source_branch == write_branch or pr else None
        ensure(not opened or (head_sha and pr['head']['sha'] == head_sha), 'PR과 브랜치가 변경되었습니다.')
        if pr:
            ensure(BODY_START in (pr['body'] or '') and BODY_END in (pr['body'] or ''),
                   '자동 생성한 배포 PR을 식별할 수 없습니다.')
        pr_source, pr_proposal = self.metadata(pr['body']) if pr else (None, None)
        state = dict(base_sha=base_sha, base_tree=base_commit['tree']['sha'], base_values=self.values(base_sha),
                     head_sha=head_sha, head_values=None, ancestor_values=None, head_source=pr_source,
                     head_proposal_id=None, merged_values=None, pr=pr,
                     rejected_sources=[pr_source] if pr_source else [], retired_sources=self.decisions.rejected_sources,
                     source_branch=source_branch, write_branch=write_branch, write_head_sha=write_head,
                     omitted_tags={name: {'sha-' + item['source_sha'][:7] for item in self.decisions.runs.values()
                                          if name in item['services']} for name in PATHS})
        # 사람이 닫으면서 브랜치를 지웠어도 같은 실행이 거절된 PR을 다시 만들지 않는다.
        if not head_sha and pr and pr['state'] == 'closed' and not pr['merged_at']:
            closed_commit = self.request('GET', f'git/commits/{pr["head"]["sha"]}')
            closed_source, closed_proposal = self.metadata(closed_commit['message'])
            ensure(closed_proposal == pr_proposal, '종료 PR의 마지막 제안을 확인할 수 없습니다.')
            state['rejected_sources'].append(closed_source)
        if head_sha:
            commit = self.request('GET', f'git/commits/{head_sha}')
            ensure(MARKER in commit['message'].splitlines(),
                   '자동 배포 브랜치에 사람이 작성한 커밋이 있습니다. 자동 갱신을 멈춥니다.')
            state['head_source'], state['head_proposal_id'] = self.metadata(commit['message'])
            state['rejected_sources'].append(state['head_source'])
            if pr and state['head_proposal_id'] != pr_proposal:
                ensure(pr['state'] == 'closed', '열린 PR과 브랜치의 제안 ID가 다릅니다.')
                # 이전 PR의 종료 이유와 무관하게 새 제안의 branch만 남은 경우다.
                pr = state['pr'] = None
            state['head_values'] = self.values(head_sha)
            if pr is None or pr['state'] == 'open' or pr['merged_at']:
                comparison = self.request('GET', f'compare/{base_sha}...{head_sha}')
                ensure({item['filename'] for item in comparison['files']} <= {VALUES_PATH},
                       '대기 PR에 이미지 태그 외 파일 변경이 있습니다.')
                state['ancestor_values'] = self.values(comparison['merge_base_commit']['sha'])
                if pr and pr['merged_at']:
                    ensure(SHA.fullmatch(pr.get('merge_commit_sha') or ''), '병합 결과 커밋을 확인할 수 없습니다.')
                    state['merged_values'] = self.values(pr['merge_commit_sha'])
        return state

    def publish(self, state, plan, body):
        if self.check_policy:
            self.check_policy()
        source_branch = state.get('source_branch', BRANCH)
        write_branch = state.get('write_branch', BRANCH)
        write_head = state.get('write_head_sha', state['head_sha'])
        # 최신 설정/사람의 결정을 확인한 뒤에만 branch ref를 갱신한다.
        ensure(self.ref('main') == state['base_sha'] and self.ref(source_branch) == state['head_sha']
               and self.ref(write_branch) == write_head,
               'GitOps main 또는 배포 브랜치가 변경되었습니다. 실패한 잡을 재실행하세요.')
        pr = state['pr'] if state['pr'] and state['pr']['state'] == 'open' else None
        if pr:
            current = self.request('GET', f'pulls/{pr["number"]}')
            ensure(current['state'] == 'open' and current['body'] == pr['body'],
                   'PR 상태 또는 검토 메모가 변경되었습니다. 자동 갱신을 멈춥니다.')
        if state['head_values'] != plan['values'] or state['head_proposal_id'] != plan['proposal_id']:
            tree = self.request('POST', 'git/trees', dict(base_tree=state['base_tree'], tree=[
                dict(path=VALUES_PATH, mode='100644', type='blob', content=plan['values'])]))
            parents = list(dict.fromkeys(filter(None, [write_head, state['base_sha']])))
            commit = self.request('POST', 'git/commits', dict(
                message=(f'chore(prod): update EMR images\n\n{MARKER}\nEMR-Source: {plan["source_sha"]}'
                         f'\nEMR-Proposal: {plan["proposal_id"]}'),
                tree=tree['sha'], parents=parents,
                author=dict(name='github-actions[bot]', email='41898282+github-actions[bot]@users.noreply.github.com')))
            if self.check_policy:
                self.check_policy()
            if write_head:
                self.request('PATCH', f'git/refs/heads/{write_branch}', dict(sha=commit['sha'], force=False))
            else:
                self.request('POST', 'git/refs', dict(ref=f'refs/heads/{write_branch}', sha=commit['sha']))
        if pr:
            current = self.request('GET', f'pulls/{pr["number"]}')
            ensure(current['state'] == 'open' and current['body'] == pr['body'],
                   '갱신 중 PR이 변경/병합/종료되었습니다. 상태 확인 후 실패한 잡을 재실행하세요.')
            if current['body'] != body:
                if self.check_policy:
                    self.check_policy()
                self.request('PATCH', f'pulls/{pr["number"]}', {'body': body})
            return current['html_url']
        ensure(not [item for item in self.pulls('open') if not self.decisions.retired(item)],
               '다른 실행이 PR을 만들었습니다. 실패한 잡을 재실행하세요.')
        if self.check_policy:
            self.check_policy()
        return self.request('POST', 'pulls', dict(
            title='chore(prod): EMR 이미지 배포 버전 갱신', head=write_branch, base='main', body=body))['html_url']


def promote(records, source_sha, run_id, api, history, digest_lookup=ecr_digest, dry_run=False):
    if getattr(api, 'decisions', Decisions()).stopped(run_id, source_sha):
        return 'operator-stopped'
    # ci-gate가 초록이어도 ARN 미설정/일부 게시 실패를 배포 성공으로 취급하지 않는다.
    for service, item in records.items():
        actual = digest_lookup(service, 'sha-' + source_sha[:7])
        ensure(actual == item['digest'], f'ECR 게시 증거의 digest 불일치: {service}')
    state = api.snapshot()
    plan = plan_update(state, records, source_sha, history)
    if plan['status'] != 'update':
        return plan['status']
    digests = {service: digest_lookup(service, tags[1]) for service, tags in plan['changed'].items()}
    original = state['pr']['body'] if state['pr'] and state['pr']['state'] == 'open' else ''
    body = pr_body(plan, digests, run_id, original)
    if dry_run:
        return body
    return api.publish(state, plan, body)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('operation', choices=['record', 'promote'])
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--dry-run', action='store_true', help='검증과 읽기만 수행; GitHub에는 쓰지 않음')
    args = parser.parse_args()
    ensure(os.environ.get('GITHUB_REPOSITORY') == APP_REPO
           and os.environ.get('GITHUB_EVENT_NAME') == 'push'
           and os.environ.get('GITHUB_REF') == 'refs/heads/main', 'EMR main push에서만 게시/배포 기록을 처리합니다.')
    source_sha, run_id = os.environ['GITHUB_SHA'], os.environ['GITHUB_RUN_ID']
    registry = os.environ['ECR_REGISTRY']
    if args.operation == 'record':
        service = os.environ['IMAGE_SERVICE']
        item = dict(schema=1, repository=APP_REPO, source_sha=source_sha, run_id=run_id,
                    service=service, image=os.environ['IMAGE_REF'], digest=os.environ['IMAGE_DIGEST'])
        validate_receipts([item], [service], source_sha, run_id, registry)
        args.directory.mkdir(parents=True, exist_ok=True)
        (args.directory / f'{service}.json').write_text(json.dumps(item, indent=2) + '\n', encoding='utf-8')
        return
    from gitops_job_recovery import Actions, ensure_no_pending
    actions = Actions(APP_REPO, os.environ.get('GITHUB_TOKEN', ''))
    decisions = actions.read_decisions()
    if decisions.stopped(run_id, source_sha):
        print('운영 결정으로 종료된 실행: 게시 기록 조회와 제안을 생략합니다.')
        return
    ensure(os.environ.get('CI_GATE_RESULT') == 'success', '전체 ci-gate 성공 후에만 PR을 갱신합니다.')
    expected = json.loads(os.environ['EXPECTED_SERVICES'])
    records = validate_receipts([json.loads(path.read_text(encoding='utf-8'))
                                 for path in sorted(args.directory.glob('*.json'))],
                                expected, source_sha, run_id, registry)
    ensure_no_pending(actions, int(run_id), records)
    result = promote(records, source_sha, run_id, GitHub(os.environ.get('GITOPS_TOKEN', ''), run_id, decisions,
                                                      actions.check_decisions),
                     GitHistory(), dry_run=args.dry_run)
    print(result)
    if os.environ.get('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as summary:
            summary.write(f'\nGitOps 배포 PR: {result}\n')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, OSError) as error:
        print(f'::error::{error}', file=sys.stderr)
        sys.exit(1)

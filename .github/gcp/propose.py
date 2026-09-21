#!/usr/bin/env python3
"""Create an immutable, human-merged GCP DR image proposal from this run's receipt."""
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

import yaml

from publish import registry_ref

APP_REPO = 'HappyGladDelightedJoy/bitcomputer-emr'
GITOPS_REPO = 'HappyGladDelightedJoy/bitcomputer-gitops'
VALUES_PATH = 'envs/gcp-dr/values.yaml'
PREFIX = 'automation/gcp-dr-images-'
BRANCH = re.compile(re.escape(PREFIX) + r'([0-9a-f]{40})-([1-9][0-9]*)')
SHA = re.compile(r'[0-9a-f]{40}')
PATHS = {'frontend': ('images', 'frontend'), 'spring-boot': ('images', 'springBoot'),
         'revision': ('revision',)}


def ensure(condition, message):
    if not condition:
        raise ValueError(message)


def branch_name(sha, run_id):
    ensure(SHA.fullmatch(sha) and re.fullmatch(r'[1-9][0-9]*', run_id), 'Invalid source SHA or run ID')
    return f'{PREFIX}{sha}-{run_id}'


def validate_receipt(records, sha, registry):
    ensure(isinstance(records, dict) and set(records) == {'frontend', 'spring-boot'},
           'Exactly both published app images are required')
    for service, record in records.items():
        expected = registry_ref(registry, service, sha).rsplit(':', 1)[0]
        ensure(isinstance(record, dict) and record.get('source_sha') == sha
               and record.get('result') in ('publish', 'reuse')
               and re.fullmatch(re.escape(expected) + r'@sha256:[0-9a-f]{64}', record.get('image', '')),
               f'Invalid receipt for {service}: source, registry and digest must match this run')


def value_nodes(text):
    root = yaml.compose(text, Loader=yaml.SafeLoader)
    seen = set()

    def check(node):
        ensure(node is not None and id(node) not in seen, 'Empty YAML or aliases are not supported')
        seen.add(id(node))
        if isinstance(node, yaml.MappingNode):
            ensure(all(isinstance(key, yaml.ScalarNode) and key.tag == 'tag:yaml.org,2002:str'
                       for key, _ in node.value), 'Only string mapping keys are supported')
            keys = [key.value for key, _ in node.value]
            ensure(len(keys) == len(set(keys)) and '<<' not in keys, 'Duplicate or merge YAML keys')
            for key, child in node.value:
                check(key)
                check(child)
        elif isinstance(node, yaml.SequenceNode):
            for child in node.value:
                check(child)
        else:
            ensure(isinstance(node, yaml.ScalarNode) and node.tag.startswith('tag:yaml.org,2002:'),
                   'Unsupported YAML scalar')

    check(root)
    found = {}
    for name, path in PATHS.items():
        node = root
        for key in path:
            ensure(isinstance(node, yaml.MappingNode), f'Missing values path: {".".join(path)}')
            node = {key_node.value: child for key_node, child in node.value}.get(key)
        ensure(isinstance(node, yaml.ScalarNode) and node.tag == 'tag:yaml.org,2002:str',
               f'Expected string at {".".join(path)}')
        found[name] = node
    ensure(SHA.fullmatch(found['revision'].value), 'values.revision must be a full app source SHA')
    return found


def rewrite_values(text, records, sha):
    nodes = value_nodes(text)
    replacements = [(node.start_mark.index, node.end_mark.index,
                     json.dumps(sha if name == 'revision' else records[name]['image']))
                    for name, node in nodes.items()]
    for start, end, value in sorted(replacements, reverse=True):
        text = text[:start] + value + text[end:]
    return text


class History:
    def ancestor(self, old, new):
        for sha in (old, new):
            ensure(SHA.fullmatch(sha), 'Ancestry checks require full SHAs')
            result = subprocess.run(['git', 'cat-file', '-e', sha + '^{commit}'],
                                    capture_output=True, timeout=30)
            ensure(result.returncode == 0,
                   f'Unknown source commit {sha}; initialize values.revision with a real app ancestor')
        result = subprocess.run(['git', 'merge-base', '--is-ancestor', old, new],
                                capture_output=True, timeout=30)
        ensure(result.returncode in (0, 1), 'Cannot establish app source ancestry')
        return result.returncode == 0


class GitHub:
    """The installation token is sent only to the selected GitOps repository API."""
    def __init__(self, token):
        ensure(token, 'GITOPS_TOKEN is required')
        self.token = token

    def request(self, method, path, payload=None, missing=False):
        request = urllib.request.Request(
            f'https://api.github.com/repos/{GITOPS_REPO}/{path}',
            data=json.dumps(payload).encode() if payload is not None else None,
            headers={'Authorization': 'Bearer ' + self.token, 'Accept': 'application/vnd.github+json',
                     'Content-Type': 'application/json', 'X-GitHub-Api-Version': '2022-11-28'}, method=method)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            if missing and exc.code == 404:
                return None
            raise ValueError(f'GitHub {method} {path.split("?")[0]} failed with HTTP {exc.code}') from exc

    def ref(self, branch):
        value = self.request('GET', 'git/ref/heads/' + urllib.parse.quote(branch, safe='/'), missing=True)
        return value['object']['sha'] if value is not None else None

    def file(self, sha):
        value = self.request('GET', f'contents/{VALUES_PATH}?ref={urllib.parse.quote(sha, safe="")}')
        ensure(value.get('type') == 'file' and value.get('encoding') == 'base64', 'Expected regular values file')
        return base64.b64decode(value['content']).decode('utf-8')

    def commit(self, sha):
        return self.request('GET', f'git/commits/{sha}')

    def changed_files(self, base, head):
        value = self.request('GET', f'compare/{base}...{head}')
        ensure(value.get('total_commits') == 1 and value.get('status') == 'ahead',
               'Proposal branch has unexpected commits; preserve it for human review')
        return [item['filename'] for item in value['files']]

    def pulls(self):
        result = []
        page = 1
        while True:
            items = self.request('GET', f'pulls?state=all&base=main&per_page=100&page={page}')
            result.extend(items)
            if len(items) < 100:
                return result
            page += 1

    def create_branch(self, branch, base, content, message):
        parent = self.commit(base)
        blob = self.request('POST', 'git/blobs', {'content': content, 'encoding': 'utf-8'})
        tree = self.request('POST', 'git/trees', {'base_tree': parent['tree']['sha'], 'tree': [
            {'path': VALUES_PATH, 'mode': '100644', 'type': 'blob', 'sha': blob['sha']}]})
        commit = self.request('POST', 'git/commits', {'message': message, 'tree': tree['sha'], 'parents': [base]})
        ensure(self.ref('main') == base, 'GitOps main moved; rerun against the latest main')
        # Creation is atomic; a collision fails. Never PATCH, force-push or delete a ref.
        self.request('POST', 'git/refs', {'ref': 'refs/heads/' + branch, 'sha': commit['sha']})
        return commit['sha']

    def create_pull(self, branch, title, body):
        return self.request('POST', 'pulls', {'head': branch, 'base': 'main', 'title': title, 'body': body})


def managed_pulls(api):
    return [pr for pr in api.pulls()
            if pr['base']['ref'] == 'main' and BRANCH.fullmatch(pr['head']['ref'])
            and (pr['head'].get('repo') or {}).get('full_name') == GITOPS_REPO]


def commit_message(sha, run_id):
    return f'chore(gcp-dr): propose app images {sha}\n\nGCP-DR-Proposal: v1\nSource-Run: {APP_REPO}/actions/runs/{run_id}'


def validate_existing(api, head, records, sha, run_id):
    commit = api.commit(head)
    ensure(commit['message'] == commit_message(sha, run_id) and len(commit['parents']) == 1,
           'Proposal branch contains human or unexpected commits; it will not be overwritten')
    parent = commit['parents'][0]['sha']
    ensure(api.changed_files(parent, head) == [VALUES_PATH]
           and api.file(head) == rewrite_values(api.file(parent), records, sha),
           'Proposal branch differs from this receipt; it will not be overwritten')
    return parent


def promote(api, history, records, sha, run_id, registry):
    branch = branch_name(sha, run_id)
    validate_receipt(records, sha, registry)
    proposals = managed_pulls(api)
    own = [pr for pr in proposals if pr['head']['ref'] == branch]
    ensure(len(own) <= 1, 'Multiple PRs use this run branch; human review is required')
    if own and own[0]['state'] == 'closed':
        return {'status': 'closed', 'url': own[0]['html_url']}
    head = api.ref(branch)
    if head:
        parent = validate_existing(api, head, records, sha, run_id)
    else:
        ensure(not own, 'Existing proposal branch was removed; do not recreate it automatically')
        parent = None
    base = api.ref('main')
    ensure(base, 'GitOps main is missing')
    current = api.file(base)
    nodes = value_nodes(current)
    old_sha = nodes['revision'].value
    if not history.ancestor(old_sha, sha):
        ensure(history.ancestor(sha, old_sha), 'Divergent app histories require human review')
        return {'status': 'stale'}
    pending = None
    for pr in proposals:
        if pr['head']['ref'] == branch:
            continue
        match = BRANCH.fullmatch(pr['head']['ref'])
        barrier = match.group(1)
        if barrier == sha:
            if pr['state'] == 'closed':
                return {'status': 'retired' if pr.get('merged_at') else 'rejected', 'url': pr['html_url']}
            pending_head = api.ref(pr['head']['ref'])
            ensure(pending_head, f'Open PR #{pr["number"]} has no branch; resolve or close it before retrying')
            validate_existing(api, pending_head, records, sha, match.group(2))
            pending = {'status': 'pending', 'url': pr['html_url']}
            continue
        # Closed different-source proposals carry no values or ancestry barrier.
        # Closing an obsolete/divergent proposal is the explicit escape hatch.
        if pr['state'] == 'closed':
            continue
        try:
            if history.ancestor(sha, barrier):
                return {'status': 'stale', 'url': pr['html_url']}
            ensure(history.ancestor(barrier, sha), 'Divergent source history')
        except ValueError as exc:
            raise ValueError(f'Open PR #{pr["number"]} has unverifiable source history; '
                             'review and close that proposal to retire its barrier') from exc
    if pending:
        return pending
    if old_sha == sha:
        ensure(all(nodes[service].value == record['image'] for service, record in records.items()),
               'Same source revision has different digests; immutable revision conflict')
        return {'status': 'noop'}
    if own:
        return {'status': 'proposed', 'url': own[0]['html_url'], 'branch': branch}
    # A run interrupted after branch creation may recover its missing PR only when
    # main is unchanged. Otherwise a NEW workflow run must create a fresh branch.
    ensure(parent is None or parent == base, 'Main moved after branch creation; start a new workflow run')
    if not head:
        head = api.create_branch(branch, base, rewrite_values(current, records, sha), commit_message(sha, run_id))
    ensure(api.ref('main') == base and api.ref(branch) == head,
           'Main or proposal branch moved; stop for human review before creating a PR')
    run_url = f'https://github.com/{APP_REPO}/actions/runs/{run_id}'
    body = '\n'.join([
        '검증·게시한 GCP DR 앱 이미지 두 개와 app revision만 변경합니다. 사람이 검토 후 병합합니다.',
        '', f'검증/게시 실행: {run_url}', f'소스: `{sha}`', f'GitOps 기준 main: `{base}`', '',
        '| 앱 | 게시한 digest |', '| --- | --- |',
        *[f'| {service} | `{record["image"]}` |' for service, record in records.items()], '',
        '`appEnabled`, chart version, SQL Proxy와 인프라 설정은 그대로입니다. DR 활성화·자동 병합은 수행하지 않습니다.',
        '각 실행은 main에서 새 브랜치를 만듭니다. 이전 제안은 보존되므로 오래된 PR을 검토 후 닫고 최신 제안만 병합하세요.',
        '병합 전 최신 main과 소스 이력 및 GitOps 검증을 확인하세요. 이후 게시가 이전 PR을 자동으로 닫지 않습니다.',
    ])
    pr = api.create_pull(branch, f'chore(gcp-dr): app images {sha[:12]}', body)
    return {'status': 'proposed', 'url': pr['html_url'], 'branch': branch}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--receipt', required=True, type=Path)
    parser.add_argument('--registry', required=True)
    args = parser.parse_args()
    try:
        ensure(os.environ.get('GITHUB_REPOSITORY') == APP_REPO
               and os.environ.get('GITHUB_EVENT_NAME') == 'workflow_dispatch'
               and os.environ.get('GITHUB_REF') == 'refs/heads/main', 'Only the app main dispatch may propose')
        result = promote(GitHub(os.environ.get('GITOPS_TOKEN')), History(),
                         json.loads(args.receipt.read_text(encoding='utf-8')),
                         os.environ.get('GITHUB_SHA', ''), os.environ.get('GITHUB_RUN_ID', ''), args.registry)
        print(json.dumps(result, ensure_ascii=False))
        if os.environ.get('GITHUB_STEP_SUMMARY'):
            with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as summary:
                summary.write(f'GCP GitOps proposal: **{result["status"]}**' +
                              (f' — {result["url"]}' if result.get('url') else '') + '\n')
        return 0
    except (ValueError, KeyError, TypeError, OSError, yaml.YAMLError, subprocess.SubprocessError) as exc:
        print(f'Proposal stopped: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())

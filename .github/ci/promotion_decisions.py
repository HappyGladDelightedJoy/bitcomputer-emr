"""보호된 EMR main에서 검토한 실행 종료·제안 인수 기록을 읽는다."""
import argparse
import base64
import json
from pathlib import Path
import re

APP_REPO = 'HappyGladDelightedJoy/bitcomputer-emr'
DECISIONS_PATH = '.github/gitops/promotion-decisions.json'
SERVICES = {'spring-boot', 'frontend', 'prescription', 'llm-gateway', 'validation-agent',
            'xraygraph', 'flask-radiology', 'seeder'}


def ensure(value, message):
    if not value:
        raise ValueError(message)


def valid_sha(value):
    return isinstance(value, str) and re.fullmatch('[0-9a-f]{40}', value)


def positive(value):
    return type(value) is int and value > 0


class Decisions:
    def __init__(self, data=None, revision=None):
        data = data if data is not None else dict(schema=1, runs=[], proposals=[])
        ensure(isinstance(data, dict) and set(data) == {'schema', 'runs', 'proposals'}
               and type(data['schema']) is int and data['schema'] == 1
               and isinstance(data['runs'], list) and isinstance(data['proposals'], list),
               '운영 결정 파일 형식을 확인하세요.')
        self.runs, self.proposals, self.revision = {}, {}, revision
        for item in data['runs']:
            ensure(isinstance(item, dict), '실행 종료 결정은 객체여야 합니다.')
            common = {'run_id', 'source_sha', 'services', 'action', 'reason'}
            extra = {'replacement_run_id', 'replacement_sha'} if item.get('action') == 'supersede' else set()
            ensure(set(item) == common | extra and item['action'] in ('abandon', 'supersede'), '실행 종료 결정 형식 오류')
            ensure(positive(item['run_id']) and item['run_id'] not in self.runs and valid_sha(item['source_sha']),
                   '실행 ID 중복 또는 원본 SHA 오류')
            ensure(isinstance(item['reason'], str) and item['reason'].strip(), '결정 사유가 필요합니다.')
            services = item['services']
            ensure(isinstance(services, list) and services and all(isinstance(name, str) for name in services)
                   and len(services) == len(set(services))
                   and set(services) <= SERVICES, '결정 대상 서비스 목록 오류')
            if extra:
                ensure(positive(item['replacement_run_id']) and item['replacement_run_id'] > item['run_id']
                       and valid_sha(item['replacement_sha']) and item['replacement_sha'] != item['source_sha'],
                       '대체 실행 식별자 오류')
            self.runs[item['run_id']] = item
        ensure(all(item.get('replacement_run_id') not in self.runs for item in self.runs.values()),
               '대체 실행의 연쇄 무효화는 허용하지 않습니다. 직접 최종 대체 실행을 지정하세요.')
        for item in data['proposals']:
            ensure(isinstance(item, dict) and set(item) == {'number', 'head_sha', 'source_sha', 'run_ids', 'action', 'reason'}
                   and item['action'] in ('handoff', 'abandon') and positive(item['number'])
                   and item['number'] not in self.proposals and valid_sha(item['head_sha'])
                   and valid_sha(item['source_sha']) and isinstance(item['reason'], str) and item['reason'].strip(),
                   '제안 인수 결정 형식 오류')
            ensure(isinstance(item['run_ids'], list) and item['run_ids']
                   and all(positive(run_id) and run_id in self.runs and self.runs[run_id]['action'] == 'abandon'
                           for run_id in item['run_ids']) and len(item['run_ids']) == len(set(item['run_ids'])),
                   '인수 제안에 포함된 원본 실행의 abandon 기록이 필요합니다.')
            self.proposals[item['number']] = item

    def stopped(self, run_id, source_sha):
        item = self.runs.get(int(run_id))
        if item:
            ensure(source_sha == item['source_sha'], '운영 결정의 실행과 원본 SHA가 다릅니다.')
        return bool(item)

    def resolved(self, api, run, current_id, records=None, scheduling=False):
        item = self.runs.get(run['id'])
        if not item:
            return False
        self.stopped(run['id'], run['head_sha'])
        if item['action'] == 'abandon':
            return True
        replacement = api.run(item['replacement_run_id'])
        ensure(replacement['head_sha'] == item['replacement_sha'] and replacement.get('event') == 'push'
               and replacement.get('head_branch') == 'main' and replacement.get('path') == '.github/workflows/ci.yml'
               and (replacement.get('repository') or {}).get('full_name') == APP_REPO
               and (replacement.get('head_repository') or {}).get('full_name') == APP_REPO,
               '대체 실행의 저장소/브랜치/원본 SHA가 다릅니다.')
        jobs = api.jobs(replacement)
        ensure(jobs.get('ci-gate', {}).get('conclusion') == 'success', '대체 실행의 ci-gate가 성공하지 않았습니다.')
        if replacement['id'] == int(current_id):
            if not scheduling:
                ensure(records and set(item['services']) <= set(records)
                       and all(records[name]['source_sha'] == item['replacement_sha']
                               and records[name]['run_id'] == str(replacement['id']) for name in item['services']),
                       '대체 실행의 필수 서비스 게시 기록이 없습니다.')
            return True
        return jobs.get('GitOps 배포 PR 생성·갱신', {}).get('conclusion') == 'success'

    def retired(self, pr):
        # PR 번호는 인수 대상의 식별자다. head_sha는 인수 시점의 감사 기록이며,
        # 인수 후 사람이 커밋을 추가해도 그 브랜치는 계속 사람의 소유로 남긴다.
        return pr['number'] in self.proposals

    @property
    def rejected_sources(self):
        return [item['source_sha'] for item in self.proposals.values()]

    def ensure_current(self, latest):
        ensure(self.revision == latest.revision, '운영 결정이 변경됐습니다. 최신 결정을 읽고 다시 실행하세요.')


def parse_decisions(text, revision=None):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            ensure(key not in result, '운영 결정 JSON의 중복 키')
            result[key] = value
        return result
    return Decisions(json.loads(text, object_pairs_hook=unique), revision)


def load_decisions(request):
    main_sha = request('GET', 'git/ref/heads/main')['object']['sha']
    ensure(valid_sha(main_sha), '신뢰할 main 커밋을 확인할 수 없습니다.')
    content = request('GET', f'contents/{DECISIONS_PATH}?ref={main_sha}')
    ensure(content.get('type') == 'file' and content.get('encoding') == 'base64' and valid_sha(content.get('sha')),
           'main의 운영 결정 파일을 읽을 수 없습니다.')
    return parse_decisions(base64.b64decode(content['content']), content['sha'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('path', type=Path)
    args = parser.parse_args()
    parse_decisions(args.path.read_text(encoding='utf-8'))
    print('운영 결정 형식 검증 통과')

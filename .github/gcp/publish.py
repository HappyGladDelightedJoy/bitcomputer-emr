#!/usr/bin/env python3
"""Publish only verified DR images; rescan a previously published immutable revision."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys


class PublishError(ValueError):
    pass


def require(value, message):
    if not value:
        raise PublishError(message)


def registry_ref(registry, service, sha):
    require(re.fullmatch(r'[a-z0-9-]+-docker\.pkg\.dev/[a-z][a-z0-9-]+/[a-z][a-z0-9-]+', registry), 'Artifact Registry 형식 오류')
    require(service in ('frontend', 'spring-boot') and re.fullmatch(r'[0-9a-f]{40}', sha), '검증한 핵심 앱과 전체 commit SHA만 게시합니다')
    return f'{registry}/{service}:sha-{sha}'


def validate_source(config, sha, repo):
    labels = config.get('config', {}).get('Labels') or {}
    require(labels.get('org.opencontainers.image.revision') == sha, '이미지 source revision 불일치')
    require(labels.get('org.opencontainers.image.source') == 'https://github.com/' + repo, '이미지 source repository 불일치')


def validate_scan(report):
    require(isinstance(report.get('Results'), list), 'Trivy 결과가 없거나 잘못됐습니다')
    blocking = [v for result in report['Results'] for v in (result.get('Vulnerabilities') or [])
                if v.get('Severity') == 'CRITICAL' and v.get('FixedVersion')]
    require(not blocking, f'수정 가능한 CRITICAL 취약점 {len(blocking)}건')


def run(command):
    result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8', check=False, timeout=1800)
    require(result.returncode == 0, f'{command[0]} 실패: {result.stderr[:1000]}')
    return result.stdout.strip()


def existing_digest(ref):
    result = subprocess.run(['crane', 'digest', ref], capture_output=True, text=True, check=False, timeout=120)
    if result.returncode == 0:
        digest = result.stdout.strip()
        require(re.fullmatch(r'sha256:[0-9a-f]{64}', digest), 'registry digest 형식 오류')
        return digest
    require(any(code in result.stderr for code in ('MANIFEST_UNKNOWN', 'NAME_UNKNOWN', '404 Not Found')),
            '태그 조회 인증/네트워크 오류: ' + result.stderr[:700])
    return None


def publish(registry, sha, repo, output):
    output.mkdir(parents=True, exist_ok=True)
    images = {}
    for service in ('frontend', 'spring-boot'):
        target = registry_ref(registry, service, sha)
        digest = existing_digest(target)
        if digest:
            scan_ref = target.rsplit(':', 1)[0] + '@' + digest
            validate_source(json.loads(run(['crane', 'config', scan_ref])), sha, repo)
            mode = 'reuse'
        else:
            scan_ref = f'bitcomputer-{service}:local'
            raw = json.loads(run(['docker', 'image', 'inspect', scan_ref]))[0]
            validate_source({'config': raw['Config']}, sha, repo)
            mode = 'publish'
        report = output / f'{service}-trivy.json'
        run(['trivy', 'image', '--scanners', 'vuln', '--format', 'json', '--output', str(report), scan_ref])
        validate_scan(json.loads(report.read_text(encoding='utf-8')))
        if not digest:
            run(['docker', 'tag', scan_ref, target])
            run(['docker', 'push', target])
            digest = existing_digest(target)
            require(digest, 'push 뒤 image digest 조회 실패')
            validate_source(json.loads(run(['crane', 'config', target.rsplit(':', 1)[0] + '@' + digest])), sha, repo)
        images[service] = {'image': target.rsplit(':', 1)[0] + '@' + digest, 'source_sha': sha, 'result': mode}
    (output / 'published.json').write_text(json.dumps(images, indent=2) + '\n', encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--registry', required=True)
    parser.add_argument('--sha', required=True)
    parser.add_argument('--repository', required=True)
    parser.add_argument('--output', required=True)
    args = parser.parse_args()
    try:
        publish(args.registry, args.sha, args.repository, Path(args.output))
        print('검증한 핵심 앱 두 개 게시/재사용 완료. 다음 job에서 GitOps PR을 제안하며 병합·DR 전환은 사람이 수행합니다.')
        return 0
    except (PublishError, ValueError, KeyError, OSError, subprocess.SubprocessError) as exc:
        print(f'중단: {exc}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())

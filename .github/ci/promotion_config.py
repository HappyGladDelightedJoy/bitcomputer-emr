"""서비스 목록·태그 경로·GitOps 잡 이름. 다른 헬퍼를 import 하지 않는다.

한 사실을 두 곳에 적어 두면 한쪽만 고쳐지고 조용히 어긋난다. 서비스를 늘리거나
잡 이름을 바꿀 때 고칠 자리를 하나로 모은다.

**여기에 외부 의존성을 넣지 않는다.** `gitops_job_recovery.py status` 는 PyYAML 을
설치하기 전에 실행되므로, 이 모듈이 PyYAML 을 끌어오면 그 단계가 깨진다.
"""

APP_REPO = 'HappyGladDelightedJoy/bitcomputer-emr'

# ci.yml 의 gitops-pr 잡 이름. 복구 워커가 실행 목록에서 이 잡을 찾는다.
GITOPS_PR_JOB_NAME = 'GitOps 배포 PR 생성·갱신'

# 이미지 8개가 values 의 태그 경로 9개로 간다. prescription 이미지 하나를
# prescription-api 와 certificate-api 가 나눠 쓰므로 그 서비스만 경로가 둘이다.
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

SERVICES = frozenset(PATHS)

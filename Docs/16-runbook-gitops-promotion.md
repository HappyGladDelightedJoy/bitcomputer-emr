# EMR CI에서 GitOps 배포 PR 생성

앱 PR과 GitOps PR은 사람이 병합한다. main CI의 이미지 빌드·스캔·ECR 게시와 전체 `ci-gate` 성공 후, **커밋을 올린 사람이 아닌 다른 한 사람이 이슈 댓글로 승인해야** 게시된 이미지의 태그를 GitOps PR으로 제안한다. 앱 PR에 배포 이미지 전체 빌드를 추가하지 않는다.

```text
앱 PR 검사 → 사람이 main 병합
→ main 이미지 빌드·스캔·게시 + E2E·DR → 전체 ci-gate 성공
→ 배포 승인 이슈 생성 → 요청자가 아닌 승인자의 approve 댓글(자기승인 불가)
→ 운영 결정·선행 실패 확인 → 게시 기록·ECR digest 재확인
→ GitOps 태그 변경 PR 생성/갱신 → GitOps 검사
→ 사람이 Merge → Argo CD 동기화
```

## 적용 전 외부 설정

인증은 **GitHub App 설치 토큰**으로 통일한다. 아래 설정은 코드 병합만으로 생성되지 않는다.

1. 조직의 GitHub App을 **bitcomputer-gitops 저장소에만** 설치한다. 저장소 권한은 Contents: read/write, Pull requests: read/write로 제한한다.
2. EMR에 `gitops-prod` environment를 만들고 **Selected branches의 Branch 규칙으로 main만** 허용한다. 같은 이름의 Tag 규칙은 추가하지 않는다. 보호 브랜치가 없는 상태의 `Protected branches only`로 대체하지 않는다.
3. 이 environment에 variable `GITOPS_APP_CLIENT_ID`와 secret `GITOPS_APP_PRIVATE_KEY`를 저장한다. private key를 repository/organization secret에 중복 저장하지 않는다. 기존 PAT `GITOPS_TOKEN`이 있다면 사용처 확인 후 폐기한다.
4. 두 저장소의 main에 사람의 리뷰·필수 검사 등 팀의 병합 보호 규칙을 적용한다. GitOps에서는 새 커밋 시 이전 승인 무효화를 권장한다. 운영 결정 파일도 EMR main의 리뷰를 거친다.
5. 기존 `AWS_CI_ROLE_ARN` 역할이 `gitops-prod` environment에서 오는 OIDC 인증도 허용하는지 확인한다. 이미지 게시 잡의 기존 main 인증과 `ecr:DescribeImages` 권한은 유지한다.
6. EMR에 repository variable `DEPLOY_APPROVERS`를 만들고 배포를 승인할 수 있는 GitHub 로그인을 쉼표로 나열한다. 현재 값은 `kjbddo,honggaheun,sooon3651`(2026-09-21 설정)이다. **요청자는 자기 배포를 승인할 수 없으므로** 요청자를 뺀 이름이 항상 하나 이상 남아야 한다 - 이름이 하나뿐이면 그 사람은 아무것도 배포할 수 없다. 대기 시간은 `APPROVAL_TIMEOUT_MINUTES`(선택, 기본 60분, 1~1440)로 조정한다. 두 값 모두 secret이 아니라 variable이며 `bitcomputer-infra`의 같은 이름 variable과 용도가 같다.

`gitops-pr`은 이 environment를 사용한다. `actions/create-github-app-token`은 대상 저장소와 쓰기 권한을 제한해 단기 토큰을 발급하고 작업 종료 시 폐기한다. 스크립트의 `GITOPS_TOKEN` 환경변수는 이 토큰이며 PAT secret을 읽지 않는다. 기본 EMR `GITHUB_TOKEN`은 EMR 실행·운영 결정 조회에 사용한다. [App 토큰 액션](https://github.com/actions/create-github-app-token), [environment 접근 제어](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments).

environment를 지정하면 AWS OIDC의 `sub`도 환경 기준으로 바뀐다. **기존 이름형 subject를 사용하는 역할**의 조건 예시는 다음과 같다. 기존 trust의 Principal·Action 등은 유지한다. immutable ID 또는 사용자 정의 subject를 쓰는 저장소라면 실제 발급 형식에 맞게 조정한다. 저장소 전체 wildcard는 사용하지 않는다. [GitHub의 AWS OIDC 설정](https://docs.github.com/en/actions/how-tos/secure-your-work/security-harden-deployments/oidc-in-aws).

```json
{
  "StringEquals": {
    "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
    "token.actions.githubusercontent.com:sub": [
      "repo:HappyGladDelightedJoy/bitcomputer-emr:ref:refs/heads/main",
      "repo:HappyGladDelightedJoy/bitcomputer-emr:environment:gitops-prod"
    ]
  }
}
```

이 설정은 별도 운영 적용 사항이다. 로컬 테스트 통과를 App 설치, environment 보호, AWS 신뢰 정책 또는 실제 배포 검증 완료로 간주하지 않는다.

## 배포 승인 게이트(2인 규칙)

빌드 **뒤**, 배포 **앞**에 사람이 한 번 멈춘다. 커밋을 올린 사람과 승인하는 사람, 둘이 본다 - `bitcomputer-infra`의 apply와 같은 규칙이다. 요청자는 자기 배포를 승인할 수 없으므로 승인 댓글은 항상 다른 사람에게서 온다. 이미지 빌드·스캔·ECR 게시(`build-push`)는 승인과 무관하게 끝난다 - 승인자가 읽을 스캔 결과가 먼저 있어야 하고, 게시된 이미지는 GitOps PR이 태그를 올리기 전까지 아무도 당기지 않는다. 승인이 없으면 `gitops-pr`이 돌지 않아 배포 제안 자체가 만들어지지 않는다.

`deploy-approval` 잡이 게이트다. `needs: [changes, build-push, ci-gate]`로 빌드 뒤에 서고, `gitops-pr`이 `needs`에 이 잡을 넣고 `needs.deploy-approval.result == 'success'`만 인정한다. 건너뛴(`skipped`) 게이트는 승인을 대신하지 않는다.

GitHub Environment의 required reviewers가 정석이지만 비공개 저장소에서 deployment protection rule은 유료 플랜을 요구한다. `bitcomputer-infra`가 같은 이유로 쓰는 이슈 댓글 게이트(`scripts/approval.py`)를 `.github/ci/approval.py`로 복사해 왔다. 원본은 그대로 두며, 승인·거부 키워드는 두 저장소에서 같다.

**이 잡은 클라우드 자격증명을 갖지 않는다.** `permissions`는 `contents: read`와 `issues: write`뿐이고 `id-token`도 `gitops-prod` environment도 없다. 승인자는 이슈에 링크된 실행의 빌드·스캔 로그를 직접 읽는다.

### 언제 이슈가 생기는가

main push에서 전체 `ci-gate`와 `build-push`가 성공하고, 바뀐 서비스가 있고, `vars.AWS_CI_ROLE_ARN`이 설정돼 있을 때만 생긴다. PR과 `workflow_dispatch`에서는 만들지 않는다. 제목은 `배포 승인: main <커밋 7자리> (실행 <run_id>)`이고, 본문에 커밋 전체 SHA, 새로 구운 이미지(`emr/<서비스>:sha-<7자리>`), 그리고 빌드·스캔이 끝난 실행 링크가 들어간다. 승인자는 이슈만 보고 무엇을 배포하는지 알 수 있어야 하며, 그 실행 링크가 판단 근거다.

승인자 목록이나 입력이 틀렸으면 이슈를 열기 전에 `--check-only` 단계에서 실패한다. 아무도 승인할 수 없는 이슈를 만들어 두고 기다리지 않는다.

### 누가 어떤 댓글을 다는가

`vars.DEPLOY_APPROVERS`(현재 `kjbddo`, `honggaheun`, `sooon3651`)에 있는 사람이 이슈에 댓글로 **`approve`**(또는 `approved`, `lgtm`)만 적는다. **요청자가 아닌 승인자 한 사람**의 승인이면 배포 PR 생성이 이어진다. 예를 들어 `kjbddo`가 올린 커밋은 `honggaheun` 또는 `sooon3651`이 승인한다. **요청자 본인의 승인은 세지 않으며**, 목록 밖 사람의 댓글도 세지 않는다. 같은 사람이 두 번 적어도 한 건이다. 문장 속에 섞인 단어는 읽지 않으므로 댓글 하나에 키워드만 적는다. 다른 말은 별도 댓글로 남긴다.

막을 때는 **`deny`**(또는 `denied`, `reject`, `rejected`)를 적는다. 한 명이라도 거부하면 즉시 멈추고, 이미 모인 승인은 무효가 된다.

### 승인되지 않으면

거부, 시간 초과(기본 60분), 잡 실패 어느 쪽이든 `gitops-pr`이 돌지 않는다. GitOps 저장소에는 아무것도 쓰이지 않고 운영 중인 이미지는 그대로다. 스크립트가 이슈에 결과를 적고 닫으므로 기록은 이슈에 남는다. 이미 ECR에 올라간 이미지는 지우지 않는다 - 다음 승인이 같은 태그를 그대로 쓴다.

다시 받으려면 그 실행의 `deploy-approval` 잡을 재실행한다(새 이슈가 열린다). 커밋을 고쳐 다시 올려도 된다. 복구 워커(`gitops-job-recovery`)는 `gitops-pr` 잡만 재실행 대상으로 보므로, 승인이 없어 건너뛴 배포를 대신 밀어 넣지 않는다.

### 되돌리려면

- **배포 제안을 되돌린다**: 이미 만들어진 GitOps PR을 병합하지 않고 닫는다. 자동 제안은 거절된 태그를 다시 올리지 않는다.
- **이미 배포됐다면**: EMR main에서 문제 커밋을 revert한다. 새 main push가 다시 빌드·승인을 거쳐 이전 이미지를 가리키는 태그를 제안한다. GitOps에서 직접 이전 태그로 되돌리는 것도 가능하며, 그 PR도 사람이 병합한다.
- **게이트를 일시적으로 끄고 싶다면**: 끄는 스위치는 두지 않았다. 끌 수 있는 게이트는 급할 때 항상 꺼진다. 승인자가 모자라면 `vars.DEPLOY_APPROVERS`에 사람을 더한다.

### 설정이 없는 환경

`vars.AWS_CI_ROLE_ARN`이 비어 있으면(포크, 변수 미설정) `gitops-pr`과 마찬가지로 `deploy-approval`도 통째로 건너뛴다. 배포가 없으므로 승인도 요청하지 않는다. 이때 `ci-gate`는 영향을 받지 않는다 - 게이트는 `ci-gate`의 `needs`에 들어 있지 않으므로 브랜치 보호의 필수 검사를 막지 않는다.

`vars.AWS_CI_ROLE_ARN`은 있는데 `DEPLOY_APPROVERS`가 없거나, 요청자를 빼고 나면 승인할 사람이 아무도 남지 않으면 게이트는 **실패한다**(이슈를 열기 전에). 배포 PR은 만들어지지 않고 빌드·스캔 결과는 남는다. 승인 없이 배포되는 경로는 만들지 않는다.


## 태그와 브랜치 처리

쓰기 대상은 GitOps 자동 제안 브랜치와 `envs/prod/values.yaml`의 등록된 이미지 태그다. main 직접 push, force push, 자동 Approve/Merge는 없다. 차트 버전·targetRevision·DB 주소·IAM 역할·시크릿 참조·YAML 주석은 유지한다.

- 8개 이미지의 9개 태그 경로를 관리한다. `prescription`은 `prescription-api`와 `certificate-api`를 함께 갱신하고 `seeder`는 `seed.data.image.tag`를 갱신한다.
- 열린 자동 PR 하나에 서비스별 변경을 누적한다. 오래된 실행이 재시도되어도 최신 태그를 낮추지 않는다.
- 이전 PR이 닫혔거나 병합됐으면 다음 제안은 `automation/emr-prod-images-<run_id>` 브랜치를 새로 만든다. 새 브랜치는 GitOps main에서 시작한다. 기존 `automation/emr-prod-images` 형식도 읽는다.
- 브랜치 생성 후 PR 생성만 실패하면 같은 실행의 브랜치를 재사용한다. 제안 ID를 확인해 중복 PR/커밋을 방지한다.
- 사람이 PR을 병합 없이 닫으면 main과 실행 중인 서비스는 바뀌지 않는다. 같은 원본 커밋과 더 오래된 실행은 거절한 제안을 다시 만들지 않는다. 새 앱 커밋은 main 기준으로 새 제안을 만든다.
- 병합과 브랜치 갱신이 겹치면 실제 `merge_commit_sha`에 포함되지 않은 태그만 다음 제안으로 넘긴다.

GitOps Close 복원은 선택 사항이다. 설치하지 않아도 거절된 태그가 다음 PR에 섞이지 않는다. 설치하면 닫힌 자동 PR 브랜치의 태그만 처리 시점의 main 값으로 정리한다. 두 저장소 PR의 병합 순서 의존성은 없다.

## 게시 검증과 일시적 실패

이미지 작업은 빌드·스캔·게시 및 digest 교차확인 후에만 `published-<service>-<run_id>` 아티팩트를 남긴다. 원본 전체 SHA, 실행 ID, 서비스, URI, digest를 기록하며 보관 기간은 30일이다.

`gitops-pr`은 main push, 전체 `ci-gate` 성공, 이미지 작업 성공, 변경 이미지 존재, ARN 설정 여부를 확인한다. 모든 빌드 대상의 게시 기록이 같은 실행/SHA인지 확인하고 ECR digest와 대조한다. 기존 미병합 이미지도 ECR에 있어야 한다. ECR 주소는 STS 계정 ID로 구성하며 조회만 하는 잡에서 Docker 로그인 토큰을 발급하지 않는다.

최신 main 설정과 PR/브랜치 상태를 재확인하고 fast-forward 쓰기만 한다. 운영 결정도 브랜치·PR 쓰기 직전에 다시 읽는다. 조건 불일치 시 쓰기를 중단한다. 서로 다른 저장소의 결정·PR·ref 갱신은 원자적이지 않으므로 동시 변경이 감지되면 결과를 확인하고 재실행한다.

첫 CI 시도의 GitOps 잡 실패/시간 초과는 `gitops-job-recovery.yml`이 처리한다. 성공한 빌드·검사·게시 기록을 재사용해 **GitOps 잡만 최대 2회 추가 재시도**한다. 선행 실패를 먼저 처리하며 한 worker의 대기는 최대 20분이다. 원래 GitOps 잡에는 downstream이 없고 worker는 Actions 쓰기·Contents 읽기만 가진다.

취소된 실행, 건너뛴 잡, 테스트가 실패한 실행을 자동 재시작하지 않는다. 일반 CI 실패도 `workflow_run` 이벤트를 만들지만 대상 GitOps 잡/성공한 gate가 없으면 worker는 `ignored`로 종료한다. GitHub 이벤트에는 개별 잡 결과 필터가 없어 이 짧은 조회 실행은 남는다.

main CI와 제안 잡의 `queue: max`는 기존 대기 실행을 보존한다. GitHub의 대기 수 제한과 [동시 실행 제어](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency)를 따른다. 취소·삭제·전달 누락 이벤트의 완전 복구를 보장하지 않으므로 실패 알림도 확인한다.

## 복구할 수 없는 실행을 끝내는 방법

아티팩트 만료, 이미지 삭제, 이력 분기처럼 재시도로 해결되지 않으면 `.github/gitops/promotion-decisions.json`을 **EMR main에 사람이 검토하여 병합**한다. 과거 체크아웃 대신 최신 main의 파일을 커밋 SHA로 고정해 읽는다. 파일 누락·중복 JSON 키·잘못된 식별자·읽기 실패를 무시하지 않는다.

다음 ID/SHA는 설명용이다. 실제 실행 URL, 원본 SHA, 원래 빌드 대상 전체 서비스 목록과 사유를 확인해 대체한다. 기록이 만료되었으면 원래 CI의 변경 목록/로그를 확인한다. 서비스 목록은 자동 추측하지 않는다.

```json
{
  "schema": 1,
  "runs": [
    {
      "run_id": 101,
      "source_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "services": ["frontend"],
      "action": "abandon",
      "reason": "게시 기록 만료. 이 실행의 배포 제안을 폐기하기로 검토함."
    }
  ],
  "proposals": []
}
```

`abandon`은 해당 실행의 배포 제안을 포기한다. 이미 배포된 main 태그를 롤백하지 않는다. 중단된 실행은 선행 장벽과 자동 재시도에서 제외한다. 이 수정이 포함된 원본 실행은 수동 재시도해도 아티팩트 다운로드 전에 제안을 생략한다. 열린 자동 PR에 남은 해당 태그는 다음 갱신에서 제외한다. 운영 결정 기록을 삭제하면 과거 실행이 다시 처리될 수 있으므로 보존한다.

새 빌드로 대체할 때는 `action: "supersede"`로 바꾸고 `replacement_run_id`, `replacement_sha`를 추가한다. 대체 실행은 더 새로운 EMR main push CI여야 하며 `ci-gate` 성공과 원래 대상 서비스 전체의 게시 기록을 확인한다. 원본 실행 자체를 대체로 지정할 수 없다.

대체 실행은 원래 실행의 처리 순서를 이어받는다. `101 → 103으로 대체`, 중간 `102`도 대기 중이면 **103 → 102 → 이후 실행** 순서로 처리한다. 103이 102를 기다리는 순환 대기를 방지하고 102의 다른 서비스도 빠뜨리지 않는다. 후속 실행은 대체 GitOps 잡 성공을 확인한다. 대체 실행도 실패하면 기존 기록을 직접 최종 대체 실행으로 수정하거나 원본 결정을 abandon으로 바꾼다. 연쇄 대체 결정은 허용하지 않는다.

결정만 변경한 CI는 새 이미지를 빌드할 필요가 없다. 병합 후 Actions의 **recover failed GitOps job → Run workflow → main → run_id**에 재개할 실패 CI 실행 ID를 넣는다. abandon이면 이후 보류된 실행, supersede면 대체 실행 또는 그 이후 보류된 실행을 선택한다. worker는 현재 결정을 읽고 필요한 선행 GitOps 잡만 재처리한다. 이 입력 자체가 검증을 생략하거나 실행을 무효화하지는 않는다.

## 사람이 PR을 인수한 경우

자동 본문 마커가 사라졌거나 브랜치에 수동 커밋이 있으면 기본적으로 중단한다. **PR을 닫기만 하면 복구된다고 가정하지 않는다.** 사람이 담당할 PR을 운영 결정의 `proposals`에 등록한다.

```json
{
  "number": 17,
  "head_sha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "source_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "run_ids": [101],
  "action": "handoff",
  "reason": "PR #17은 사람이 수정하여 마무리하고 이후 자동 제안과 분리함."
}
```

이 객체는 `proposals` 배열에 넣는다. `run_ids`에는 그 PR에 누적된 원본 실행들을 기록하고 모두 `runs`의 abandon 항목으로 등록한다. `source_sha`는 되살리지 않을 마지막 EMR 기준 커밋, `head_sha`는 인수 시점의 GitOps head다. 배포하지 않고 종료할 때는 `action: "abandon"`도 가능하다. 이 결정은 PR을 자동으로 닫지 않는다.

인수 PR은 번호로 식별해 자동 탐색·쓰기에서 제외한다. 인수 후 새 커밋이 추가되어도 자동 제안이 다시 막히지 않는다. 다음 제안은 main에서 별도 브랜치로 만들며 인수 PR과 과거 태그를 복사하지 않는다. **브랜치 삭제나 마커 복원은 필요 없다.** 인수 PR을 사람이 Merge할 때는 최신 main과 배포 내용을 별도로 검토한다.

선택적인 GitOps Close 복원도 설치했다면 인수 PR의 자동 본문 블록을 제거한다. 복원 스크립트는 본문 마커 또는 자동 head 커밋 마커가 없으면 `human-owned`로 종료한다. GitOps 토큰은 EMR 결정 파일을 읽을 권한이 없어 이 표시를 별도로 사용한다.

## 검증 범위와 운영 한계

- ARN 미설정의 기존 notice/push 생략을 유지한다. 전체 CI 재실행은 기존 IMMUTABLE 태그 재게시와 충돌할 수 있으므로 제안 복구에는 GitOps 잡만 재실행한다.
- GitHub의 [재실행 제한](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/re-run-workflows-and-jobs)은 30일·50회다. 실행/이미지 삭제 또는 제한 초과는 운영 결정으로 처리한다. 실행 목록의 API 한도를 넘으면 누락 없이 처리했다고 가정하지 않고 중단한다.
- 재실행은 원래 커밋의 workflow를 사용한다. 수정 전 코드에 새 로직이 소급 적용되지 않는다. 예전 PAT은 폐기하고 예전 구현의 수동 재실행 대신 새 실행 또는 검토된 운영 결정을 사용한다.
- 같은 서비스의 이력이 분기되거나 main과 자동 PR이 충돌하면 태그를 임의로 고르지 않는다. 제안을 인수/폐기하고 main·후속 빌드 기준을 정리한다. 일부 서비스만 배포하고 나머지를 성공으로 숨기는 부분 배포 정책은 도입하지 않았다.
- 열린 PR 갱신은 main을 부모로 연결해 최신 설정을 보존한다. 종료 뒤에는 새 main 기반 브랜치를 사용해 이전 제안의 커밋 사슬을 이어가지 않는다.
- 승인 게이트는 요청자가 아닌 누군가가 이슈에 `approve`를 적었다는 사실만 보장한다. 그 사람이 실제로 실행 로그를 읽었는지는 보장하지 않는다. 이슈 본문에 커밋·이미지·실행 링크를 모두 싣는 이유가 그것이고, 이슈가 닫힌 기록이 감사 자료다.
- 승인 대기 중에는 main의 다음 배포가 뒤에서 기다린다. 대기 시간(`APPROVAL_TIMEOUT_MINUTES`)을 늘릴수록 그 줄이 길어진다.
- 최초 운영 실행에서 App 인증, ECR 조회, PR 생성·검사, 사람의 Merge 후 Argo CD 반영을 별도로 확인한다.

## 로컬 검증

Python 3.11과 PyYAML 6.0.2를 사용한다. 최종 gate 테스트는 실제 Bash를 실행하므로 Windows에서는 **Git Bash의 bin 폴더를 PATH에 추가**한다.

```bash
python -m pip install PyYAML==6.0.2
python .github/ci/promotion_decisions.py .github/gitops/promotion-decisions.json
python -m unittest discover -s .github/ci -p 'test_*.py' -v
actionlint -ignore '^unexpected key "queue" for "concurrency" section\.' .github/workflows/ci.yml .github/workflows/gitops-job-recovery.yml
```

actionlint 1.7.12는 `queue` 키 진단만 제외한다. 대기열 값은 테스트하고 GitHub의 실제 workflow 검증도 별도로 확인한다. 테스트는 실제 YAML 편집, Git 이력, 실패 후 재개, 운영 결정과 쓰기 경합을 검사한다. GitHub/ECR 호출 경계는 대체하므로 운영 저장소와 AWS를 변경하지 않는다.

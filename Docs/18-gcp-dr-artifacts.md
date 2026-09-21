# GCP DR 이미지 게시

`GCP DR artifacts`는 기존 AWS CI와 별개인 수동 검증/게시 workflow다. AWS ECR·IAM·클러스터가 없어도 GCP용 두 이미지를 준비할 수 있다. 앱 실행은 기존 `docker,dr` 프로파일과 Redis AUTH/TLS/CA 대응을 사용하며 AI·MQ를 배포하지 않는다. 새 Dockerfile은 없다.

1. PR에서는 `.github/gcp`/workflow 계약만 검사한다. Docker 검증은 Actions의 `GCP DR artifacts` → Run workflow에서 수행한다.
2. `publish=false`: API 회귀 검사(기존 CI의 known-failure 제외 규칙 유지), 웹 lint/test, 두 앱 Compose 빌드·기동, AI/MQ 없는 스택 health, 수정 가능한 CRITICAL 취약점 검사를 실행한다.
3. main + `publish=true`: 위 검증에 성공한 이미지 artifact를 다음 job에서 읽고, Environment `gcp-dr` 승인 후 GitHub OIDC/WIF로 AR에 게시한다. 클러스터·DB·Route 53 권한은 없다.
4. 두 digest와 전체 source SHA를 `gcp-dr-published-digests/published.json`에 남긴다. 게시에 성공한 뒤 `gitops-pr` job이 같은 실행의 artifact를 읽고 `HappyGladDelightedJoy/bitcomputer-gitops` main으로 PR을 제안한다. 변경은 `envs/gcp-dr/values.yaml`의 `images.frontend`, `images.springBoot`, `revision` 세 문자열뿐이다. `appEnabled`, chart version, SQL Proxy digest, SQL·Redis·기타 인프라 값과 AWS 환경은 바꾸지 않는다. 병합과 DR 활성화는 사람이 수행한다.

Environment `gcp-dr`는 main만 허용하고 필요한 승인자를 지정한다. GCP 게시에는 `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_PUBLISH_SERVICE_ACCOUNT`, `GCP_PROJECT_ID`, `GCP_REGION`, `GCP_IMAGES_REPOSITORY=emr-images` variables를 설정한다. infra bootstrap의 `github_publish.emr` output을 사용한다. GCP 인증은 OIDC/WIF이며 장기 GCP key와 PAT는 필요 없다.

GitOps PR에는 별도로 같은 Environment의 variable `GITOPS_APP_CLIENT_ID`와 secret `GITOPS_APP_PRIVATE_KEY`를 설정한다. GitHub App은 **선택한 저장소 `bitcomputer-gitops`만** 설치 대상으로 정하고 Contents: read/write, Pull requests: read/write 권한을 부여한다. workflow는 AWS와 같은 SHA 고정 `actions/create-github-app-token`으로 해당 저장소에만 단기 설치 토큰을 발급하고 job 종료 때 폐기한다. PR job에는 GCP OIDC 권한이 없다. App 설정이 누락되면 PR job은 오류로 종료하며 이미 게시한 이미지와 30일 보관 artifact는 유지된다. PAT나 다른 인증으로 우회하거나 조용히 성공 처리하지 않는다. 설정 후 실패한 job을 재실행할 수 있다.

처음 자동 제안을 켜기 전 GitOps main의 실제 프로젝트 설정을 확정하고 `revision`을 EMR 저장소에 존재하는 전체 40자 commit SHA로 초기화한다. 예시의 반복 문자 SHA는 실제 commit이 아니므로 이력 검사에서 중단된다. 기준 revision은 게시하려는 소스의 조상이어야 한다. 두 앱은 한 revision에서 함께 게시되므로 독립적인 앱별 revision 혼합은 지원하지 않는다.

제안 브랜치는 `automation/gcp-dr-images-<전체 source SHA>-<run ID>`다. 새 실행은 항상 GitOps main에서 시작하며 이전 PR의 파일을 복사하지 않는다. 같은 실행 재시도는 기존 브랜치의 단일 자동 commit, 변경 파일, 세 값과 게시 영수증이 정확히 맞는지 검사한 후 기존 PR을 그대로 반환한다. 브랜치 생성 후 PR API만 실패했으면 main이 그대로일 때 빠진 PR만 생성한다. 그 사이 main이 바뀌었으면 새 workflow 실행이 필요하다. 사람이 추가한 commit이나 다른 파일·값 변경을 감지하면 중단하며 기존 브랜치를 수정하거나 삭제하지 않는다.

main revision과 **열린** 관리 대상 PR의 source SHA를 실제 Git 조상 관계로 비교한다. 더 최신 main/열린 제안이 있으면 오래된 실행을 건너뛰고, 분기되었거나 확인할 수 없는 이력은 중단한다. 닫힌 PR은 다시 열지 않는다. 닫고 병합하지 않은 같은 source를 새 실행으로 다시 제안하지 않으며, 다음 source는 main에서 별도 PR을 만든다. **다른 source의 닫힌 PR은 이력 차단 대상에서 제외**하므로 과거에 삭제되거나 분기된 이력이 미래 실행을 영구적으로 막지 않는다. 문제가 있는 열린 PR은 오류에 표시된 PR 번호를 사람이 검토 후 닫아 차단을 해제한다. main revision 자체가 잘못됐으면 main을 올바른 실제 app revision으로 수정해야 한다. 삭제된 브랜치도 열린 PR의 head 이름에 남은 source로 이력을 검사한다. 같은 source의 열린 PR이 있으면 기존 branch와 영수증의 일치를 검사하고 새 실행은 `pending`으로 종료해 기존 PR 링크를 표시한다. 같은 source에서 digest가 바뀌면 충돌로 중단한다.

새 source의 PR이 생겨도 이전 PR은 자동으로 닫거나 삭제하지 않는다. 오래된 제안은 사람이 검토 후 닫고 최신 제안만 병합한다. `stale`, `pending`, `rejected`, `retired`, `closed`, `noop` 결과는 쓰기 없이 요약에 남는다. 이 검사는 **제안 생성 시점**의 회귀 방지이며 이미 열린 오래된 PR의 수동 병합까지 차단하는 서버 정책은 아니다. 병합 전에 최신 main·source와 GitOps 검증 결과를 다시 확인해야 한다. PR 생성은 release lock 생성·chart 게시·Argo CD 활성화·DR 전환을 대신하지 않는다.

태그는 `sha-<전체 40자 commit>`이며 AWS의 7자 태그는 그대로 둔다. immutable 태그가 이미 있으면 정확한 source repository/전체 SHA를 확인하고 **기존 이미지 자체를 다시 스캔**한 뒤 재사용한다. 같은 SHA에서 base image를 새로 빌드한 결과로 기존 태그를 덮어쓰지 않는다. 보안 패치된 재빌드를 게시하려면 새 소스 commit으로 새로운 태그를 만든다. 조회 403/네트워크 오류를 "태그 없음"으로 간주하지 않는다.

CI 전용 Compose overlay는 OCI source label과 API curl healthcheck를 추가한다. 원본 DR Compose의 API wget 검사는 현재 Java 이미지에 설치한 curl과 달라 `--wait` 방식에 맞지 않으므로 별도 overlay에서 수정했다. 기존 AWS Compose 설정은 바꾸지 않는다. 테스트 암호는 매 run 임의 생성하며 운영 secret을 사용하지 않는다.

```sh
python -m pip install PyYAML==6.0.3
python -m unittest discover -s .github/gcp/tests -v
```

로컬 helper/문법 테스트는 실제 Docker 빌드·GCP push·GKE 업무 검증을 대체하지 않는다. main에 없는 브랜치에서도 publish=false 검증은 가능하다. WIF는 main 전용이므로 병합 전 cloud PoC는 운영자 단기 인증으로 별도 승인된 게시를 수행한다.

# GCP DR 이미지 게시

`GCP DR artifacts`는 기존 AWS CI와 별개인 수동 검증/게시 workflow다. AWS ECR·IAM·클러스터가 없어도 GCP용 두 이미지를 준비할 수 있다. 앱 실행은 기존 `docker,dr` 프로파일과 Redis AUTH/TLS/CA 대응을 사용하며 AI·MQ를 배포하지 않는다. 새 Dockerfile은 없다.

1. PR에서는 `.github/gcp`/workflow 계약만 검사한다. Docker 검증은 Actions의 `GCP DR artifacts` → Run workflow에서 수행한다.
2. `publish=false`: API 회귀 검사(기존 CI의 known-failure 제외 규칙 유지), 웹 lint/test, 두 앱 Compose 빌드·기동, AI/MQ 없는 스택 health, 수정 가능한 CRITICAL 취약점 검사를 실행한다.
3. main + `publish=true`: 위 검증에 성공한 이미지 artifact를 다음 job에서 읽고, Environment `gcp-dr` 승인 후 GitHub OIDC/WIF로 AR에 게시한다. 클러스터·DB·Route 53 권한은 없다.
4. GitOps에 반영할 두 digest와 전체 source SHA는 `gcp-dr-published-digests/published.json`에 남는다. 이를 release 입력과 GitOps values에 검토 후 반영한다. 자동 PR 생성·병합·DR 전환은 하지 않는다.

Environment는 main만 허용하고 `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_PUBLISH_SERVICE_ACCOUNT`, `GCP_PROJECT_ID`, `GCP_REGION`, `GCP_IMAGES_REPOSITORY=emr-images` variables를 설정한다. infra bootstrap의 `github_publish.emr` output을 사용한다. private key/PAT는 필요 없다.

태그는 `sha-<전체 40자 commit>`이며 AWS의 7자 태그는 그대로 둔다. immutable 태그가 이미 있으면 정확한 source repository/전체 SHA를 확인하고 **기존 이미지 자체를 다시 스캔**한 뒤 재사용한다. 같은 SHA에서 base image를 새로 빌드한 결과로 기존 태그를 덮어쓰지 않는다. 보안 패치된 재빌드를 게시하려면 새 소스 commit으로 새로운 태그를 만든다. 조회 403/네트워크 오류를 "태그 없음"으로 간주하지 않는다.

CI 전용 Compose overlay는 OCI source label과 API curl healthcheck를 추가한다. 원본 DR Compose의 API wget 검사는 현재 Java 이미지에 설치한 curl과 달라 `--wait` 방식에 맞지 않으므로 별도 overlay에서 수정했다. 기존 AWS Compose 설정은 바꾸지 않는다. 테스트 암호는 매 run 임의 생성하며 운영 secret을 사용하지 않는다.

```sh
python -m pip install PyYAML==6.0.3
python -m unittest discover -s .github/gcp/tests -v
```

로컬 helper/문법 테스트는 실제 Docker 빌드·GCP push·GKE 업무 검증을 대체하지 않는다. main에 없는 브랜치에서도 publish=false 검증은 가능하다. WIF는 main 전용이므로 병합 전 cloud PoC는 운영자 단기 인증으로 별도 승인된 게시를 수행한다.

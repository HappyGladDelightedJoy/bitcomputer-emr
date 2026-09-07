# EMR CI에서 GitOps 배포 PR 생성

앱 PR과 GitOps PR은 사람이 검토하고 Merge한다. 기존 main 이미지 빌드·스캔·ECR 게시를 유지하고, 전체 `ci-gate` 성공 뒤에 GitOps 배포 PR 생성/갱신을 추가한다. PR에서 배포 이미지 전체를 추가 빌드·스캔하지 않는다.

```text
앱 PR 검사 → 사람이 main 병합
→ 기존 main CI: 이미지 빌드·스캔·게시 + E2E·DR → ci-gate
→ 게시 기록과 ECR digest 확인 → GitOps 태그 변경 PR 생성/갱신
→ GitOps 검사 → 사람이 Merge → Argo CD 동기화
```

## 설정과 수정 범위

- 앱 저장소의 기존 `AWS_CI_ROLE_ARN`을 사용한다. ECR 재확인은 현재 앱 역할의 `ecr:DescribeImages` 권한으로 수행한다. 추가 Terraform/IAM 변경은 필요하지 않다.
- 앱 저장소의 `GITOPS_TOKEN`에 `HappyGladDelightedJoy/bitcomputer-gitops`의 **Contents: read/write, Pull requests: read/write** 권한이 필요하다. Fine-grained PAT이라면 조직의 승인과 만료 여부도 확인한다. 토큰은 로그에 출력하지 않는다.
- GitOps PR의 검사를 실행할 수 있는 별도 토큰을 사용한다. 기본 EMR `GITHUB_TOKEN`은 다른 비공개 저장소를 수정하는 토큰으로 사용하지 않는다.
- 쓰기 대상은 GitOps `automation/emr-prod-images` 브랜치와 `envs/prod/values.yaml`의 이미지 태그뿐이다. main 직접 push, force push, 자동 Merge/Approve, AWS 배포 명령은 없다.
- `prescription` 이미지는 `prescription-api`와 `certificate-api`를 함께 갱신한다. `seeder`는 `seed.data.image.tag`를 갱신한다. 나머지는 같은 이름의 app 태그에 대응한다.
- 차트 버전, DB 주소, IAM 역할, 시크릿 참조, 기타 설정과 YAML 주석을 보존한다. Helm 차트 게시 파이프라인은 변경하지 않는다.

## PR을 병합하지 않았을 때

열린 배포 PR 하나에 서비스별 변경을 누적한다.

main CI와 PR 갱신 작업에는 `queue: max`를 설정한다. `cancel-in-progress: false`만 있으면 실행 중인 CI는 보존돼도 이전 **대기 실행**은 새 실행으로 교체될 수 있다. 서비스별 변경만 빌드하므로 대기 실행을 함께 보존해야 한다. GitHub의 최대 대기 수는 100개이며, 한도를 넘어 취소되거나 사람이 취소한 실행은 해당 실행을 확인하고 다시 실행해야 한다. 자세한 동작은 [GitHub 동시 실행 제어 문서](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency)를 따른다.

제안 ID를 branch 커밋과 PR 본문에 함께 기록한다. 이전 PR이 병합/거절된 후 새 branch 커밋만 남아도, 서로 다른 제안을 혼동하지 않고 PR 생성을 복구한다. 병합과 branch 갱신이 겹쳤다면 GitHub의 실제 `merge_commit_sha`에 포함되지 않은 이미지 변경을 다음 제안으로 넘긴다.

| 상황 | 처리 |
| --- | --- |
| 프론트 A 배포 PR을 미병합한 채 백엔드 B CI 성공 | 같은 PR에 프론트 A + 백엔드 B를 함께 제안 |
| 같은 서비스의 새 커밋 C CI 성공 | 그 서비스만 C로 갱신, 다른 미병합 서비스는 보존 |
| 이전 실행 A가 늦게 종료/재실행 | git 조상 관계를 확인해 더 최신 태그를 유지 |
| 동일 실행 재시도 | 같은 PR을 재사용; 태그가 같으면 불필요한 커밋을 생성하지 않음 |
| PR 병합 후 동일 실행 재시도 | 이미 적용된 태그면 새 PR을 만들지 않음 |
| 사람이 PR을 병합 없이 닫음 | 같은 커밋과 더 오래된 실행은 제안을 다시 생성하지 않음 |
| 거절 후 더 새로운 앱 커밋 성공 | 새 PR을 생성하되 이전 PR에서 거절한 다른 서비스 태그는 가져오지 않음 |
| GitOps main의 DB 주소 등 설정 변경 | 최신 main 설정 위에 미병합 이미지 태그를 누적 |
| main과 미병합 PR에서 같은 서비스 태그를 각각 변경 | 자동 갱신 중단; 사람이 충돌을 해결 |
| 대기 브랜치에서 사람이 설정/주석/다른 파일 또는 커밋을 변경 | 자동으로 덮어쓰지 않고 중단 |

새 커밋으로 배포 PR이 갱신되면 검토 대상도 바뀐다. 병합 담당자는 **최신 diff와 GitOps 검사 결과**를 다시 확인한다. GitHub가 이를 강제하려면 GitOps 저장소에 필수 검사와 새 커밋 시 기존 승인 무효화 규칙을 별도로 설정해야 한다.

## 게시 확인과 실패 처리

각 이미지 작업은 기존 빌드·스캔·push 및 digest 교차확인 후에만 `published-<service>-<run_id>` 아티팩트를 남긴다. 기록에는 원본 커밋 전체 SHA, 실행 ID, 서비스, 이미지 URI와 digest가 들어간다.

`gitops-pr`은 다음을 모두 확인한다.

1. EMR `main` push이며 전체 `ci-gate`와 이미지 작업이 성공했다.
2. 변경된 이미지가 있고 ARN이 설정돼 있다.
3. 빌드 대상 모든 서비스의 기록이 있으며 다른 실행/커밋의 기록이나 중복 기록이 없다.
4. ECR의 실제 digest가 게시 기록과 일치한다. 이전 미병합 이미지도 ECR에 존재한다.
5. GitOps main, 배포 브랜치와 PR 상태가 읽은 이후 변경되지 않았다. 브랜치 갱신은 fast-forward만 허용한다.

조건 미충족 또는 확인 오류 시 PR을 갱신하지 않는다. 이미지 게시 후 다른 테스트가 실패해도 배포 PR을 만들지 않는다. ARN 미설정에 대한 기존 notice와 push 생략 동작도 유지한다.

## 재실행과 운영 확인

- GitOps PR 생성/갱신만 실패하면 **Re-run failed jobs**로 `gitops-pr`을 재실행한다. 이미지 재빌드 없이 같은 실행의 성공한 게시 기록을 재사용한다.
- branch push 후 PR 생성만 실패한 경우에도 재실행으로 PR 생성을 복구한다.
- 이 변경은 기존 ECR의 IMMUTABLE 정책이나 이미지 재게시 로직을 바꾸지 않는다. 전체 CI를 다시 실행하면 기존 `sha-<7>` 재게시가 실패할 수 있으므로 PR 갱신 재시도에 전체 재실행을 사용하지 않는다.
- 게시 기록 보관 기간은 30일이다. 기록이 없거나 ECR 이미지가 삭제됐으면 검증 없이 진행하지 않는다.
- 토큰 권한/만료/조직 승인을 수정한 뒤 실패한 잡을 재실행한다. 대기 PR을 사람이 수정해 중단된 경우에는 해당 PR에서 수동으로 마무리하거나 닫고 새로운 앱 커밋으로 다시 제안한다.
- 쓰기 직전 또는 갱신 중 사람/다른 실행이 PR을 변경하면 실패로 알린다. PR과 branch 상태를 확인하고 실패한 잡만 재실행한다. 자동으로 PR을 다시 열거나 병합하지 않는다.

첫 main 실행에서는 GitOps PR의 서비스별 이전/새 태그와 ECR digest, GitOps 검사 성공, 사람의 병합 후 Argo CD 반영을 확인한다. 첫 실행 전까지 실제 `GITOPS_TOKEN`의 쓰기 권한과 운영 ECR 조회 성공을 검증했다고 간주하지 않는다.

## 로컬 검증

```bash
python -m pip install PyYAML==6.0.2
python -m unittest discover -s .github/ci -p 'test_*.py' -v
actionlint -ignore '^unexpected key "queue" for "concurrency" section\.' .github/workflows/ci.yml
```

actionlint 1.7.12는 GitHub의 `queue` 키를 아직 지원하지 않으므로 해당 진단만 제외한다. 대기열 값은 테스트에서 확인하고 GitHub의 실제 워크플로 검증도 통과해야 한다.

테스트는 실제 YAML 태그 변경과 git 커밋 이력, CI의 실행 조건 및 최종 게이트를 확인한다. GitHub/ECR 외부 호출은 테스트 경계에서 대체하며 운영 저장소나 AWS를 수정하지 않는다.

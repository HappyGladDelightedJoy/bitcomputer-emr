# 15. GCP PoC 발견

2026-09-02. GKE 위에 **AI 를 걷어낸 3-tier MVP** 를 올린 결과다.

`14-poc-findings.md` 가 EKS 의 것이고, 이 문서는 GCP 의 것이다.

---

## 결론

돌아갔다. 외부 ALB 로 들어가 로그인하고 Cloud SQL 을 조회하는 전 경로가
실물로 확인됐다.

```
외부 ALB     HTTP 200
로그인        admin · 200 · JWT 발급
disease      50,941건      AWS 기준선과 일치
diagnose     505,954건     AWS 기준선과 일치
```

다만 **적재가 에러 없이 6.5%만 된 상태로 끝난 적이 있다.** 건수를 기준선과
맞춰 보지 않았으면 못 잡는다.

---

## 1. `LOAD DATA` 가 행 끝 백슬래시에서 조용히 무너진다

**가장 위험했다.** 에러도 경고도 없이 3,347건만 들어가고 종료 코드 0 이었다.

원인은 데이터 한 줄이다.

```
K669,복막의 상세불명 장애,Disorder of peritoneum/ unspecified\
```

MySQL 이 행 끝의 `\` 를 이스케이프로 읽어 **다음 줄을 이어 붙인다.** 두 행이
한 행이 되면서 필드 수가 어긋나고, 뒤가 연쇄적으로 무너진다.

개행도 섞여 있었다 — 50,942줄 중 46,300줄이 CRLF.

**해결:**

```sql
FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '"' ESCAPED BY ''
```

CR 은 `tr -d '\r'` 로 먼저 지운다.

### 단계마다 건수가 달랐다

```
그냥 적재           3,347    6.5%
CR 만 제거          50,940   1건 모자람
CR + ESCAPED BY ''  50,941   정확
```

**중간의 50,940 이 함정이다.** 거의 맞아 보여서 넘어가기 쉽다. 그 1건을
추적해서 백슬래시를 찾았다.

### AWS 에도 해당한다

`load_disease_bulk.sql` 이 `ESCAPED BY '\\'` 를 쓰고 있었다. AWS PoC 가
안 걸린 것은 **그 파일을 안 썼기 때문**이다 — `import_master_codes.py` 를
썼고, 그것은 배치 INSERT 에 백슬래시를 이스케이프한다.

```python
value.replace("\\", "\\\\").replace("'", "''")
```

레포에 깨진 대안 경로가 남아 있던 것이므로 함께 고쳤다.

---

## 2. MySQL 8.4 는 기본이 ENTERPRISE_PLUS

```
Invalid Tier (db-custom-1-3840) for (ENTERPRISE_PLUS) Edition
```

`--edition=ENTERPRISE` 를 명시해야 `db-custom` 티어를 받는다. 8.0 은 이 제약이
없어 문서를 그대로 따르면 8.4 에서만 막힌다.

---

## 3. Cloud SQL root 는 `SET GLOBAL` 을 못 한다

```
you need (at least one of) the SUPER or SYSTEM_VARIABLES_ADMIN privilege(s)
```

관리형이라 서버 변수를 못 만진다. `local_infile` 은 클라이언트 플래그
(`mysql --local-infile=1`)만으로 충분하다.

---

## 4. GKE 인증 플러그인이 별도다

```
CRITICAL: ACTION REQUIRED: gke-gcloud-auth-plugin ... was not found
```

클러스터는 정상인데 `kubectl` 만 안 붙는다. 2022년부터 분리됐다.

```bash
gcloud components install gke-gcloud-auth-plugin
```

---

## 5. `kubectl cp` 가 Windows 경로를 거부한다

```
error: one of src or dest must be a local file specification
```

드라이브 문자의 `:` 를 원격 구분자로 읽는다. 우회:

```bash
gzip -c big.csv | kubectl exec -i pod -- sh -c 'cat > /tmp/x.gz'
```

60MB → 4.2MB 라 전송도 빨라진다.

---

## 6. 로그인 경로는 `/api/user/login`

`/api/auth/login` 이 아니다. CSRF 토큰도 필요하다 — 없으면 403.

```
GET  /api/user/login    XSRF-TOKEN 쿠키 획득
POST /api/user/login    X-XSRF-TOKEN 헤더로 동봉
```

---

## 7. 3-tier 에서 프론트 rewrite 가 처음 실전에 든다

AWS 는 ALB 가 `/api/*` 를 Spring 으로 직행시켜 `next.config.ts` 의 rewrite 가
안 탄다. **로컬 compose 에서만 타던 코드다.**

GCP 3-tier 는 `/api/*` 가 Web 을 거치므로 그 rewrite 가 배포 환경에서 처음
돈다.

### `spring-boot` 이름을 유지하는 shim

`API_UPSTREAM = "http://spring-boot:8080"` 이 빌드타임에 구워져 있다. 이름을
바꾸면 GCP 용 이미지를 따로 구워야 하고 단일 이미지 원칙이 깨진다.

```yaml
kind: Service
metadata: {name: spring-boot}      # 이름 유지
spec:
  ports: [{port: 8080, targetPort: 80}]
---
kind: Endpoints                     # selector 없음 — 직접 준다
subsets:
  - addresses: [{ip: <내부 ALB IP>}]
    ports: [{port: 80}]
```

이름은 그대로 두고 목적지만 내부 ALB 로 바꿔친다.

---

## 8. 파이프가 종료 코드를 삼킨다

`cmd | tail -3` 의 종료 코드는 `tail` 의 것이다. 백그라운드 잡이 `exit 0` 으로
보고되는데 실제로는 실패한 경우가 이번에 두 번 있었다.

```bash
cmd 2>&1 | tail -3; echo "EXIT=${PIPESTATUS[0]}"
```

**클라우드 무관하다.** EKS 재구축에서도 같은 방식으로 실패가 가려졌다.

---

## PoC 와 목표의 차이

| | PoC | 목표 |
|---|---|---|
| 레지스트리 | `docker.io/cuhun` | Artifact Registry |
| DB 접속 | Private IP + PSA | 같음 |
| HTTPS | 없음 | 필요 |
| 도메인 전환 | 미설정 | Cloud DNS / Route53 |
| 형상 | Standard · replicas 1 | Warm 인지 Pilot Light 인지 미정 |

**Autopilot 이면 Pilot Light 가 거의 공짜다.** 파드 단위 과금이라 replicas 0
이면 클러스터 요금만 남는다. 이번엔 Standard 로 세웠으니 형상을 정할 때 다시
본다.

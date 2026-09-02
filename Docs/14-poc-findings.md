# PoC 가 드러낸 것

2026-09-01, EKS 위에 전체 스택을 실제로 올려 본 결과. 설계 문서
`09`~`13` 에서 **고쳐야 할 열두 곳**을 여기 모으고, 각 문서에는 링크만 건다.

**열둘 중 일곱이 "실패했는데 성공처럼 보이는" 부류다.** 파드는 Running 이고,
스크립트는 종료 코드 0 을 내고, 콘솔은 초록인데 결과가 틀린 것들이다. PoC 를
돌리지 않았다면 전부 배포 당일에 나왔을 것이다.

---

## 무엇을 세웠나

```
EKS          bitcomputer-poc · k8s 1.34 · ap-northeast-2
노드          general t3.medium x3 (a/b/c) · ai c6i.xlarge x1
파드          9개 전부 Ready
ALB          Gateway API 가 생성 · /* · /api/* · /storage/*
RDS          MySQL 8.4.9 db.t3.medium
ElastiCache  cache.t3.medium
AmazonMQ     RabbitMQ 4.2 mq.m7g.medium 단일
ArangoDB     인클러스터 + EBS
EFS          RWX · 마운트타깃 3 AZ
```

목표 형상과 일부러 다르게 둔 것: public 클러스터 엔드포인트(내 IP 만),
internet-facing ALB, VPC 를 eksctl 이 생성, RDS 단일 AZ·백업 0일, MQ 단일
인스턴스, NAT Single. **전부 비용과 디버깅 속도 때문이고, 조일 때 다시
시험해야 한다.**

적재 결과는 로컬 기준선과 일치했다.

```
RDS      disease 50,941 · diagnose 505,954
Arango   visits 1,190 (합성 120) · orders 7,001
X-ray    202건 · roiMask=cv_lung_heart_v1 · embedding=densenet121_imagenet_1024
```

---

## 1. SQUID 가중치 — S3·initContainer 설계가 불필요하다

**해당 문서:** `11 §4.4`, `12 §81`

두 문서가 "가중치를 S3 에 올리고 initContainer 로 받는다", "체크섬을 검증한다"
고 적었다. **저장소에 `.pth` 가 하나도 없다.**

```
services/radiology-legacy/squid_exp1_256_mask/
  config.py  discriminator.py  squid.py  tools.py      32KB, 전부 소스
```

가중치가 아니라 **모델 정의 코드**이고, 이미 `flask-radiology` 이미지 안
`/app/AI_BackEnd` 에 들어 있다. 그 이미지를 initContainer 로 쓰면 끝난다.

```yaml
initContainers:
  - name: squid-loader
    image: <registry>/flask-radiology:<tag>
    command: ["sh", "-c", "cp -r /app/AI_BackEnd/. /weights/"]
    volumeMounts: [{ name: weights, mountPath: /weights }]
```

**S3 도 IRSA 도 체크섬도 필요 없다.** "가중치가 바뀌었는데 이미지가 그대로면
engineStatus 가 real 인데 모델이 다르다" 는 경고도 성립하지 않는다.

다만 **부모 디렉터리째 넣어야 한다**는 제약은 그대로다. 로더가
`SQUID_MODEL_DIR` 의 부모를 AI_BackEnd 루트로 보고 거기서 `config.py` 와
`model_loader.py` 를 강제로 로드한다.

---

## 2. AmazonMQ 는 TLS 전용이고 컨슈머에 그 자리가 없었다

**해당 문서:** `10 §RabbitMQ`, `12 §61~68`

문서가 "RabbitMQ → AmazonMQ" 마이그레이션은 적었지만 **평문 5672 가 없다는
사실과 그 결과를 안 적었다.** AmazonMQ 는 `amqps://...:5671` 하나만 연다.

```
Spring            SPRING_RABBITMQ_SSL_ENABLED 로 해결.  코드 수정 0
validation-agent  pika.ConnectionParameters 에 ssl_options 가 없었다
```

`services/validation-agent/app/rabbit_worker.py` 에 `RABBITMQ_SSL_ENABLED`
토글을 추가했다. **기본값은 꺼짐이다** — 켜짐을 기본으로 두면 평문 브로커를 쓰는
로컬 compose 가 조용히 깨진다.

**이 실패가 위험한 이유:** `ssl_options` 없이 5671 에 붙으면 그냥 연결 오류가
난다. 그 오류는 "브로커가 없다" 와 구별되지 않아, 원인을 네트워크·SG 쪽에서
찾게 된다.

문서에 **"MQ 를 관리형으로 옮길 때 모든 컨슈머의 TLS 지원을 함께 확인한다"** 를
넣어야 한다.

---

## 3. Gateway API `targetType` 기본값은 `ip` 가 아니다

**해당 문서:** `11 §Gateway API`, `12 §24`

문서가 "`ip` Target Type 으로 EKS Pod 등록" 이라고만 적었다. **명시하지 않으면
컨트롤러가 `instance` 로 추론하고 ALB 가 아예 생기지 않는다.**

```
TargetGroup port is empty. When using Instance targets,
your service must be of type 'NodePort' or 'LoadBalancer'
```

우리 Service 는 전부 ClusterIP 다. 필요한 것은 별도 CRD 하나와 그 참조다.

```yaml
apiVersion: gateway.k8s.aws/v1
kind: TargetGroupConfiguration
metadata: { name: default-tgc }
spec:
  defaultConfiguration:
    targetType: ip
---
kind: LoadBalancerConfiguration
spec:
  defaultTargetGroupConfiguration:
    name: default-tgc        # 문자열이 아니라 객체다
```

---

## 4. `LoadBalancerConfiguration` 의 실제 스키마

**해당 문서:** `11 §Gateway API`, `12 §29`

문서가 "인증서·스킴 같은 ALB 고유 설정은 이 CRD 로 붙인다" 고 적었는데, 실제로
확인한 것 셋.

```
targetType         이 CRD 필드가 아니다.  TargetGroupConfiguration 쪽이다
v1beta1            폐기됐다.  v1 을 쓴다
defaultTargetGroupConfiguration   { name: ... } 객체다
```

AWS LB Controller **v3.5.0** 기준이다. 문서의 "v2.13 이상" 하한은 여전히
맞지만, 지금 릴리스는 v3 대이고 Gateway 컨트롤러가 기본 활성이다.

---

## 5. RDS 마스터 사용자 이름이 `root` 가 아니다

**해당 문서:** `12 §RDS-2`, `10 §7`

로컬 compose 는 `MYSQL_USER=root` 다. RDS 는 마스터 사용자를 따로 정하므로
(`emr_admin`) 그 값을 그대로 쓰면 접속이 거부된다.

**오류 문구가 비밀번호 문제처럼 보인다** — `Access denied ... (using password:
YES)`. 사용자 이름이 원인이라는 단서가 없다.

ConfigMap 에 `MYSQL_USER` 를 명시하고, 문서에 로컬과의 차이를 적는다.

---

## 6. RDS 생성 비밀번호의 `#` 이 옵션 파일을 자른다 (실제 결함)

**해당 파일:** `apps/api/scripts/import_master_codes.py`

`--mysql-mode local` 이 만드는 `defaults-extra-file` 이 비밀번호를 **따옴표 없이**
썼다.

```ini
password=abc#def       ← MySQL 은 # 부터 주석으로 읽는다
```

RDS 가 생성한 비밀번호에 `#` 이 실제로 들어 있었다. 서버는 잘린 값을 받고
`Access denied ... (using password: YES)` 를 낸다 — **값이 잘렸다는 사실은
어디에도 나오지 않는다.**

따옴표와 이스케이프를 넣어 고쳤다. `manage_master_user_password` 를 쓰는 한
비밀번호를 우리가 못 고르므로, **옵션 파일을 만드는 모든 자리가 같은 처리를
해야 한다.**

---

## 7. 런북의 `LOAD DATA` 서술이 코드와 다르다

**해당 문서:** `07 §3`

런북이 "`LOAD DATA` 로 넣는다" 고 적었는데 코드는 **배치 INSERT** 다.

사소해 보이지만 판단 근거가 틀린 상태였다. **RDS 는 `local_infile` 이 기본
꺼짐**이라, 실제로 `LOAD DATA LOCAL INFILE` 이었다면 파라미터 그룹을 고쳐야
했다. 문서만 보고 계획했다면 없는 작업을 넣었을 것이다.

---

## 8. CheXpert 아카이브가 심볼릭 링크다 + 시더가 0건에도 성공한다

**해당 문서:** `07 §5`, `12 §데이터 적재`

`services/xray-rag/archive/{train,valid}` 는 디렉터리가 아니라 **kagglehub
캐시로 가는 심볼릭 링크**다.

```
valid -> ~/.cache/kagglehub/datasets/ashery/chexpert/versions/1/valid
```

**로컬에서는 보이지 않는다.** 링크가 유효하니 시더가 그냥 읽는다. 그런데 이걸
어디로든 옮기는 순간 — 이미지 빌드, tar, 컨테이너 복사 — 링크만 가고 내용은
안 간다. `tar -h` 로 dereference 해야 한다.

**증상이 이 프로젝트의 그 유형이었다.**

```
missing files : 202
corpus total  : 0건
[exited with code 0]        ← 성공으로 끝난다
```

**시더가 202건 전부 없는데 0 을 반환했다.** CI 가 이걸 돌리면 green 이다.

고칠 것 둘.

```
1. missing 이 대상 전체와 같으면 0 이 아닌 종료 코드를 낸다   ← 더 중요하다
2. 적재 Job 설계에 "심볼릭 링크는 dereference" 를 명시한다
```

`12 §데이터 적재` 는 "etl 이미지에 CSV 를 포함해 빌드" 라고 적었는데, X-ray 는
CSV 가 아니라 **이미지 13MB 를 어떻게 넣을지**가 문제다. 링크를 그대로 두면
Job 이 조용히 0건을 적재한다.

---

## 9. ETL 출력이 비결정적이다 — 적재 Job 설계에 걸린다

**해당 문서:** `12 §데이터 적재`

`graph_normalize.py` 를 같은 입력으로 다시 돌리면 출력 CSV 가 달라진다. 값은
같고 **`match_candidates` 안의 순서만 다르다** — 집합 순회 비결정성이다.

```
- ...|dementia ['21.06]|치매 '|치매 ['21.06]
+ ...|dementia ['21.06]|치매 ['21.06]|치매 '
```

두 파일에서 1,843줄이 바뀐다.

**설계가 데이터 해시로 Job 이름을 정한다.** `12 §데이터 적재` 의
`name: etl-load-<sha7>` 이 그것이다. 출력이 비결정적이면 **데이터가 안 바뀌어도
매번 새 sha 가 나오고**, ArangoDB 를 truncate 하는 적재 Job 이 불필요하게
다시 돈다.

고칠 것 둘 중 하나.

```
a. match_candidates 를 정렬해 결정론적으로 만든다        근본 해결
b. Job 이름을 출력 CSV 가 아니라 입력(엑셀) 해시로 정한다  우회
```

**a 를 권한다.** b 는 ETL 로직이 바뀌어도 같은 sha 가 나와 재적재를 건너뛴다.

---

## 10. ArangoDB 벡터 인덱스가 꺼진 채로 돌았다

**해당 문서:** `09`, `11 §4`, `12 §80`

문서가 "`xray_graph_db` — X-ray 그래프, 벡터 인덱스 dim=1024 cosine" 이라고만
적었다. **그 인덱스를 쓰려면 `arangod` 를 특정 플래그로 띄워야 한다는 것을 안
적었다.**

```yaml
# compose 에는 있다
command: ["arangod", "--experimental-vector-index"]
```

K8s 매니페스트를 쓰면서 이 플래그를 빠뜨렸고, 그 결과가 또 이 부류였다.

```
시딩          202건 등록 성공
POST /infer   200 OK
유사도 검색     결과를 낸다
```

**전부 정상으로 보인다.** 실제로는 이렇게 내려가 있었다.

```
WARNING app.db.repositories: Vector AQL not supported
  ([HTTP 400][ERR 1540] usage of unknown function 'APPROX_NEAR_COSINE()');
  falling back to brute-force cosine
```

그리고 스키마 초기화 때도 이미 말하고 있었다.

```
{'field': 'globalErrorEmbedding', 'status': 'unsupported',
 'error': 'vector index feature is not enabled.'}
```

**앱은 정직하다.** 조용히 속이지 않고 경고를 남기고 brute-force 로 내려간다.
문제는 그 경고가 **로그에만 있고 응답에는 없다**는 것이다. 202건 규모에서는
성능 차이가 눈에 띄지 않아 **화면으로는 절대 잡을 수 없다.**

플래그를 넣고 확인했다.

```
[init] ensure vector indexes
[done] vector_supported=True
   globalErrorEmbedding     created
   leftLungErrorEmbedding   created
   rightLungErrorEmbedding  created
   heartErrorEmbedding      created
```

**문서에 넣을 것:** ArangoDB 를 어디에 띄우든 벡터 인덱스 플래그가 필요하다
(3.12 에서 `--experimental-vector-index` 가 `--vector-index` 로 바뀌었다).

> **정정 (2026-09-02).** 여기 원래 "기동 로그의 `vector_supported` 를 배포 확인
> 항목에 넣는다" 고 적었다. **그 검사는 무의미하다.** `vector_supported` 는
> `add_index` 호출이 예외를 안 냈다는 뜻일 뿐이다.
>
> 다음 날 재구축한 클러스터가 `vector_supported=True` 를 내면서 모든 질의를
> brute-force 로 처리하고 있었다. 인덱스를 **빈 컬렉션에서** 만들었기 때문이다 —
> 벡터 인덱스는 k-means 로 학습하는데 학습할 문서가 없었다. 인덱스 목록에는
> `trainingState: ready` 로 멀쩡히 보인다.
>
> **실제로 봐야 하는 것은 적재 후 질의 로그에 `brute-force` 경고가 없는 것이다.**
> 순서도 함께 고쳤다 — 적재가 끝난 뒤 시더가 인덱스를 만든다
> (`ensure_vector_indexes(..., rebuild=True)`).

---

## 11. 레포를 옮길 때 CI 시크릿이 조건을 잃는다

**해당 문서:** `12 §72`

org 레포로 옮기며 시크릿 넷을 새로 넣었는데 `JWT_SECRET` 이 64바이트 미만이었다.
`compose e2e` 와 `dr stack` 이 둘 다 기동에서 죽었다.

```
jwt.secret 이 너무 짧습니다. HS512 서명에는 최소 64바이트가 필요합니다.
```

**부팅 시 검증이 있어서 즉시 드러났다** — 이건 잘 만들어진 쪽이다. 검증이
없었다면 서명이 약한 채로 돌았을 것이다.

**문서에 넣을 것:** 시크릿에 형식 요건이 있는 것은 이름 옆에 적는다.

```
JWT_SECRET   base64, 64바이트 이상 (HS512).  `openssl rand -base64 64`
```

이름만 나열한 목록으로는 옮길 때 조건이 함께 가지 않는다.

---

## 12. public 엔드포인트는 IP 가 바뀌면 끊긴다 — private 이 오히려 안정적이다

**해당 문서:** `11 §EKS`, `12 §20`

PoC 라 `publicAccessCIDRs` 를 내 IP `/32` 로 좁혀 열었다. **작업 중에 그 IP 가
바뀌어 `kubectl` 이 통째로 끊겼다.**

```
183.98.203.16  →  14.63.9.229
Unable to connect to the server: dial tcp 3.39.79.84:443: i/o timeout
```

`aws eks update-cluster-config` 로 갱신해야 다시 붙는다. 클러스터 설정 변경이라
반영에도 시간이 걸린다.

**이것이 목표 형상을 뒷받침한다.** private-only + Bastion + SSM 이면 이 문제가
없다 — 접근 경로가 IP 에 묶여 있지 않다. PoC 에서 "디버깅이 3배 느려진다"는
이유로 미룬 방식이 **운영에서는 오히려 덜 끊긴다.**

문서에 넣을 것: public 엔드포인트를 임시로 쓸 때는 **IP 변경 시 복구 명령**을
함께 적어 둔다.

```bash
aws eks update-cluster-config --name <cluster> --region <region>   --resources-vpc-config publicAccessCidrs=$(curl -s https://checkip.amazonaws.com)/32,endpointPublicAccess=true,endpointPrivateAccess=true
```

---

## 덤 — 설계가 걱정한 것 하나는 K8s 에서 저절로 풀린다

`09 §5.1`, `10 §7.1`, `12` 가 반복해 경고한 것: **적재 스크립트가 compose 를
거치지 않아 `USE_PSPNET_ROI` 가 런타임과 어긋난다.**

K8s 에서는 시더를 파드 안에서 돌리므로 **런타임과 같은 ConfigMap 을 읽는다.**

```
$ kubectl exec <xraygraph-pod> -- sh -c 'echo $USE_PSPNET_ROI'
false
```

로컬에서는 호스트 스크립트가 compose 를 우회해서 생긴 함정이었다. 다만
**"적재 Job 과 런타임 파드가 같은 ConfigMap 을 본다" 는 요구는 그대로 유지한다** —
저절로 지켜지는 것과 보장된 것은 다르다.

---

## stub 응답은 결함이 아니다

화면에 `stub` 배지가 뜨는 것은 **의도한 설정**이다.

```
LLM_PROVIDER=stub      ConfigMap
LLM_API_KEY=""         Secret
```

PoC 라 상류 키 없이 전 경로를 돌리려고 그렇게 뒀다.
`services/prescription/llm_provider.py:16` 이 그 값을 읽어 결정론적 고정 응답을
낸다. **배지가 뜨는 것 자체가 설계대로 동작한다는 증거다** — 스텁을 실제 추론인
척하지 않는다.

게이트웨이는 정상이다. 프라이빗 노드에서 상류까지 실제로 나간다.

```
$ kubectl exec deploy/llm-gateway -- python -c "... urlopen('https://api.openai.com/v1/models')"
egress OK (HTTP 401)  0.4s
```

401 은 **키가 없다**는 뜻이지 못 나간다는 뜻이 아니다. NAT 가 산다는 증거이기도
하다. 실제 추론으로 바꾸려면 `LLM_API_KEY` 를 채우고 `LLM_PROVIDER=real` 로
바꾼 뒤 호출자 넷을 재시작하면 된다.

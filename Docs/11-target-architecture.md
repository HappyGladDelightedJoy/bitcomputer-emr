# 목표 아키텍처

BitComputer EMR 을 AWS 에 올렸을 때의 전체 그림. 결정 근거는
[10-aws-deployment-design.md](10-aws-deployment-design.md) 에, 현재 상태 실측은
[09-current-infrastructure.md](09-current-infrastructure.md) 에 있다.

이 문서는 **다섯 축을 한 장으로 잇는다** — 전체 구조 / 테라폼이 만드는 것 /
클러스터가 만드는 것 / 데이터 저장소 / CI·CD.

> **이 설계 중 아홉 곳이 PoC 에서 틀린 것으로 드러났다.**
> [14-poc-findings.md](14-poc-findings.md) 에 모아 뒀다. 본문에는 해당 자리마다
> 표시해 두었으니 그 링크를 따라간다.

## 2026-09-03 이후 — 이 문서는 목표값의 최신본이 아니다

**최신 목표값은 `bitcomputer-infra` 레포의
`docs/2026-09-03-prod-layers-design.md` 다.** 그것이 `feat/prod-layers` 와
`feat/helm-chart` 두 브랜치의 계약이고, 이름·변수·출력·values 키는 거기가
기준이다.

이 문서는 **결정에 이른 근거**를 담는 자리로 남긴다. 아래 여섯은 NAT 없는
EKS PoC 이후 뒤집혔으니, 본문을 읽을 때 감안한다.

| 본문 서술 | 지금 |
|---|---|
| Regional NAT 하나 | **NAT 가 없다.** 인터넷 라우트 0, 상류 LLM(Bedrock)도 VPC 엔드포인트로 간다 |
| 관리형 노드그룹 `general` / `ai` | eksctl 은 `system` 하나. `general`·`ai` 는 **Karpenter NodePool** |
| kustomize `overlays/{dev,prod}` | **Helm umbrella 차트** + `envs/prod/values.yaml`. `apps/`·`overlays/` 삭제 |
| CI 가 `kustomize edit set image` | `envs/prod/values.yaml` 의 이미지 태그를 고친다 |
| 테라폼 레이어 여섯 | `15-vpc-endpoints`(14종)·`45-karpenter`·`47-argocd` 가 더 있다 |
| ArgoCD 를 helm 으로 클러스터에 설치 | **관리형 Argo CD(EKS Capability).** 컨트롤 플레인에서 돌고 GitHub 은 CodeConnections, ECR 은 capability 역할로 닿는다. NAT 없이 git 을 볼 길이 이것뿐이었다(2026-09-04) |

**ECR 저장소도 7개가 아니라 16개다.** NAT 가 없으니 Karpenter·external-secrets
같은 플랫폼 이미지까지 `emr/mirror/*` 로 미러링해야 한다. ArgoCD 자체는 관리형이라
미러하지 않는다.

---

## 1. 전체 구조

```mermaid
flowchart TB
  subgraph edge["엣지 (AWS 글로벌)"]
    U["브라우저"]
    CF["CloudFront<br/>WAF · TLS · 정적 캐시"]
  end

  subgraph vpc["VPC — public 서브넷 없음"]
    IGW["IGW<br/>부착만. 라우팅에 쓰지 않는다"]

    subgraph priv["private subnet"]
      BAS["bastion<br/>SSM Session Manager"]
      ALB["ALB<br/>Gateway API 가 생성"]

      subgraph eks["EKS (private endpoint)"]
        FE["frontend<br/>Next SSR"]
        SB["spring-boot<br/>업무 API·인증"]
        RX["prescription-api"]
        CT["certificate-api"]
        XR["xraygraph"]
        GW["llm-gateway"]
        VA["validation-agent"]
        AR[("ArangoDB<br/>EBS")]
        ARGO["ArgoCD"]
      end

      RDS[("RDS MySQL")]
      EC[("ElastiCache")]
      MQ[("AmazonMQ")]
      EFS[("EFS<br/>images-storage")]
    end
  end

  S3L[("S3 로그")]
  S3X[("S3 X-ray")]
  LLM["상류 LLM API"]

  U --> CF
  CF -->|VPC origin| ALB
  ALB -->|"/*"| FE
  ALB -->|"/api/*"| SB
  ALB -->|"/storage/*"| XR

  SB --> RX
  SB --> CT
  SB --> XR
  SB --> RDS
  SB --> EC
  SB --> MQ
  SB --> EFS

  MQ --> VA
  VA --> RX
  RX --> AR
  RX --> GW
  CT --> GW
  XR --> AR
  XR --> S3X
  GW -->|VPC 엔드포인트| LLM

  eks -.로그.-> S3L
```

**진입점은 CloudFront 하나다.** 프론트와 API 가 같은 오리진 아래 있어 CORS·SameSite
재설계가 필요 없다 — 인증이 쿠키 기반이라 이 이득이 크다.

**public 서브넷이 없다.** 공인 IP 를 가진 자원이 하나도 없다.

```
ALB       private   CloudFront VPC origin 이 직접 닿는다
bastion   private   SSM Session Manager — 인바운드도 공인 IP 도 불필요
IGW       VPC 에 부착만  라우팅에 쓰이지 않는다
```

**IGW 는 CloudFront VPC origin 이 요구해서 붙인다** — 그 기능이
각각 "이 VPC 가 인터넷과 통할 수 있다"는 표시로 IGW 를 요구한다. 라우팅 테이블에는
넣지 않는다.

### 1.1 CloudFront VPC origin 요구사항

**`ap-northeast-2` 는 지원된다.** AWS 지원 리전 표에 있고 **AZ 예외도 없다** —
도쿄·버지니아 등은 특정 AZ 가 제외돼 있는데 서울은 깨끗하다.

```
IGW      VPC 에 부착돼 있어야 한다        라우팅 테이블에는 넣지 않는다
ALB SG   보안 그룹이 붙어 있어야 한다
NACL     인바운드는 평가되지 않는다        아웃바운드가 ephemeral(1024-65535)을 허용해야 한다
```

SG 인바운드는 둘 중 하나로 연다.

| | 방법 | 시점 |
|---|---|---|
| A | CloudFront 관리형 프리픽스 리스트 | 오리진 생성 **전에도** 가능 |
| B | 서비스 관리형 SG `CloudFront-VPCOrigins-Service-SG` | 오리진 생성 **후에만** |

**B 가 더 좁다** — 우리 배포에서 오는 트래픽으로만 제한된다. 다만 오리진을 만든
뒤에야 존재하므로 적용 순서가 한 단계 늘어난다.

> 이름이 `CloudFront-VPCOrigins-Service-SG` 로 시작하는 SG 를 직접 만들지 않는다.
> AWS 예약 패턴이다.

> gRPC 와 Lambda@Edge 오리진 트리거는 VPC origin 에서 지원되지 않는다. 둘 다
> 우리와 무관하다.

**클러스터 밖으로 나가는 트래픽이 전부 VPC 엔드포인트를 지난다.** 상류 LLM 호출도
Bedrock 이라 마찬가지다 — **인터넷으로 나가는 경로가 없다**(§2.0).

### 1.1 `/storage/*` 가 따로 있는 이유

`xraygraph` 는 나머지 내부 서비스와 달리 **브라우저가 직접 읽는 경로를 갖는다.**

```python
app.mount("/storage", StaticFiles(directory=STORAGE_DIR), name="storage")
```

추론 응답의 `heatmapPath` 를 Spring 이 `XRAY_API_PUBLIC_BASE_URL` 로 절대 URL 로
만들어 브라우저에 준다. 브라우저는 그 주소로 히트맵 PNG 를 가져간다.

**`xraygraph` 를 ClusterIP 로만 두면 분석은 되는데 이미지가 안 뜬다.** 그래서
`/storage/*` HTTPRoute 가 필요하다. 2단계에서 히트맵을 S3 로 옮기면 이 경로는
CloudFront 가 대신하고 이 라우트는 사라진다(§4.3).

---

## 2. 테라폼이 만드는 것

### 2.0 확정 파라미터

레이어를 쓰기 전에 정해야 하는 값들이다. **바꾸는 비용이 특히 큰 것들이라**
먼저 못박는다 — 서브넷은 만든 뒤 크기를 못 바꾸고, 리전을 바꾸면 전부 재생성이다.

| 항목 | 값 |
|---|---|
| 리전 | `ap-northeast-2` (서울) |
| 보조 리전 | `us-east-1` — **CloudFront 용 WAF·ACM 전용.** 프로바이더 alias 로만 쓴다 |
| AZ | `a`, `b`, `c` — 3개 |
| 환경 | `dev`, `prod` — **VPC 부터 분리** |
| 서브넷 | `/24` |

```
prod  10.0.0.0/16
  private   10.0.10.0/24  (a)   10.0.11.0/24  (b)   10.0.12.0/24  (c)   ALB · EKS 노드 · 파드 · bastion
  data      10.0.20.0/24  (a)   10.0.21.0/24  (b)   10.0.22.0/24  (c)   RDS · ElastiCache · AmazonMQ · EFS

dev   10.1.0.0/16   (동일 배치)
```

**public 서브넷이 없다**(§1). `10.0.0.0/24`~`10.0.9.0/24` 를 비워 두어 나중에
필요하면 추가할 수 있다 — 서브넷은 **늘릴 수 있고 크기만 못 바꾼다.**

**데이터 계층을 별도 서브넷으로 뺀 이유가 `/24` 때문이다.** VPC CNI 는 **파드마다
VPC IP 를 할당**한다 — IP 를 먹는 것은 노드 수가 아니라 파드 수다. RDS·ElastiCache
가 같은 서브넷에 있으면 그만큼 파드가 쓸 IP 가 준다.

`/24` 는 AWS 예약 5개를 빼고 **251개**다. `m5.large` 기준 노드 하나가 ENI 3개 ×
10 IP = 약 29개를 잡으므로 **서브넷당 노드 8대**까지 들어간다. 지금 워크로드가
파드 25~40개라 충분하다.

> **VPC CNI prefix delegation 을 켜면 얘기가 달라진다.** ENI 마다 `/28`(16개)을
> 통째로 잡아 IP 소모가 급증한다. `/24` 에서는 켜지 않는다.

**AZ 를 3개로 둔 이유는 AmazonMQ 다.** RabbitMQ 클러스터 배포는 **노드 3개를 서로
다른 AZ 3곳에** 둔다. EKS 자체는 2개면 되지만 MQ 가 3개를 요구한다.

ArangoDB 가용성은 AZ 개수와 무관하다 — **EBS 는 몇 개를 두든 단일 AZ 에 묶인다.**

**NAT 를 두지 않는다.** 예전에는 Regional NAT 하나를 두고 "상류 LLM 만 그리로
나간다"고 적었는데, **PoC 에서 그 하나마저 없앨 수 있음이 확인됐다.**

```
이미지 풀    ecr.api · ecr.dkr · s3(gateway)     VPC 엔드포인트
상류 LLM     Bedrock Converse (SigV4)            VPC 엔드포인트
로그·SSM     logs · ssm · ec2messages 등          VPC 엔드포인트
```

`bitcomputer-poc` 에서 **인터넷 라우트가 0 인 채로** 이미지 풀·IRSA·Bedrock
Converse·ALB·새 노드 조인·X-ray 추론이 전부 통과했다.

> **상류 LLM 을 Bedrock 으로 고정하는 것이 전제다.** 외부 API(OpenAI 등)를
> 쓰려면 NAT 가 다시 필요해진다. 그때는 이 절이 되살아난다.

**IGW 도 CloudFront VPC origin 요구 때문에 부착만 하고 라우팅에는 쓰지 않는다.**

**`c6i.xlarge` 는 `a`·`b`·`c` 전부에서 쓸 수 있다**(계정에서 확인). 노드그룹의
서브넷을 좁힐 필요가 없다.

> 다른 계정·리전으로 옮길 때는 다시 확인한다. 없는 AZ 가 있으면 노드그룹 생성이
> 실패한다.
>
> ```bash
> aws ec2 describe-instance-type-offerings --location-type availability-zone >   --filters Name=instance-type,Values=c6i.xlarge --region ap-northeast-2 >   --query 'InstanceTypeOfferings[].Location' --output text
> ```

> **환경 둘은 비용이 두 배다.** 클러스터·RDS 가 각각 하나씩 더 든다.
> `dev` 는 RDS 단일 AZ·작은 노드로 줄이는 것을 권한다.

### 2.1 사이징

| 대상 | 타입 | 근거 |
|---|---|---|
| 노드 `general` | `t3.medium` × **2~4** | frontend·spring·경량 API 4개·ArangoDB |
| 노드 `ai` | `c6i.xlarge` × **1~2** | xraygraph 파드 하나뿐이라 최소 1 |
| RDS | `db.t3.medium` | 질의가 산발적이라 버스터블이 맞다 |
| ElastiCache | `cache.t3.medium` | 세션·캐시 전용 |
| AmazonMQ | `mq.m7g.medium` × **3** | 클러스터 최소 사양. RabbitMQ **4.2** |
| 백업 | **7일** | RDS 자동 백업 · **AWS Backup**(EBS) — §4.5 |

**`ai` 노드그룹만 c 계열인 이유가 둘이다.**

**t3 는 버스터블이다.** CPU 크레딧이 마르면 **베이스라인 20%** 로 떨어진다. 추론은
짧고 굵게 CPU 를 전부 쓰는 작업이라 크레딧이 빠르게 마르고, 마른 뒤의 성능은
예측이 어렵다.

**코어 수가 성능을 직접 정한다.** 실측이 **14코어에서 3~4초**였다. torch 추론은
코어를 병렬로 쓰므로 코어가 줄면 그만큼 늘어난다.

```
14 vCPU (실측)      3~4초
 4 vCPU (c6i.xlarge) 10~12초 예상
 2 vCPU (t3.medium)  20~30초 예상 + 크레딧 소진 시 그 이상
```

웹 타임아웃이 60초라 실패하지는 않지만, 20초를 넘기면 사용자는 화면이 멈춘 것으로
느낀다.

### 2.2 범위에서 뺀 것

**모니터링·알람·옵저버빌리티는 이번 범위가 아니다.** 로그 수집용 S3 는 만들되
수집 파이프라인은 나중에 붙인다.

```mermaid
flowchart LR
  subgraph L0["00-bootstrap"]
    B1["state S3 버킷"]
    B2["GH Actions OIDC 역할"]
  end
  subgraph L1["10-network"]
    N1["VPC · subnet<br/>(EKS 태그 포함)"]
    N2["RT · IGW"]
    N3["VPC 엔드포인트 8종"]
  end
  subgraph L2["20-security"]
    S1["SG"]
    S2["IAM"]
  end
  subgraph L3["30-data"]
    D1["RDS<br/>인스턴스 + 부속"]
    D2["ElastiCache"]
    D3["AmazonMQ"]
    D4["S3 ×2 · EFS<br/>AWS Backup"]
  end
  subgraph L4["40-platform"]
    E1["bastion"]
    E2["CloudFront"]
    E3["WAF (us-east-1)"]
    E4["VPC origin"]
  end
  subgraph L5["50-app"]
    A1["지금은 자원 없음"]
  end

  L0 --> L1 --> L2
  L2 --> E1
  E1 --> L3
  L3 -.ALB 생성 이후.-> E2
```

**`40-platform` 은 두 번에 나눠 적용된다.** bastion 은 `20-security` 다음에
바로 필요하고, CloudFront 는 ALB 가 생긴 뒤에야 만들 수 있다. 같은 레이어인데
적용 시점이 갈리는 유일한 곳이다.

| 레이어 | 자원 | 비고 |
|---|---|---|
| `00-bootstrap` | state 버킷, GH Actions OIDC 역할, **ECR ×7** | 로컬 state 로 만들고 마이그레이션 |
| `10-network` | VPC, subnet, RT, IGW, 서브넷 태그 | **서브넷 EKS 태그를 여기서 붙인다** |
| `20-security` | SG, IAM | 클러스터 SG ID 대신 CIDR 을 소스로 |
| `30-data` | **RDS**, ElastiCache, AmazonMQ, S3 ×2, EFS, **AWS Backup** | RDS 는 `deletion_protection` + `prevent_destroy` 로 잠근다 |
| `40-platform` | bastion / CloudFront, WAF, VPC origin | **두 번에 나눠 적용한다** — bastion 은 일찍, CloudFront 는 ALB 생성 이후 |
| `50-app` | 없음 | 앱 배포는 gitops 몫이다. **왜 비어 있는지** 를 남기려고 존재한다 |

> 레이어 이름은 `bitcomputer-infra` 레포의 `modules/` 가 기준이다. 예전 문서가
> `40-edge` 라고 쓴 자리가 여기다.

### 테라폼이 만들지 않는 것

| 자원 | 누가 | 이유 |
|---|---|---|
| EKS 클러스터·노드그룹 | eksctl | IRSA·애드온을 훨씬 적은 코드로 처리 |
| ALB · 리스너 · TG | Gateway API 컨트롤러 | 컨트롤러가 만들고 소유한다 |
| ASG | EKS 관리형 노드그룹 | 노드그룹이 ASG 를 직접 만든다 |
| EBS 볼륨 | EBS CSI + PVC | 정적 생성은 파드를 AZ·노드에 못 박는다 |
| Route53 · VPN | 나중 단계 | |

### 상태 관리

```
키      s3://<bucket>/<env>/<layer>/terraform.tfstate
잠금     S3 네이티브 락 (use_lockfile) — DynamoDB 불필요
참조     레이어 간은 SSM Parameter Store (terraform_remote_state 아님)
환경     workspace 아님. 키 접두사로 분리
```

`terraform_remote_state` 는 하위 레이어의 state 구조에 상위를 결합시킨다. SSM 을
쓰면 결합이 **이름 하나**로 줄고 K8s 매니페스트와 CI 도 같은 값을 읽는다.

---

## 3. 클러스터에서 만드는 것

```mermaid
flowchart TB
  subgraph ek["eksctl — cluster.yaml"]
    C1["클러스터<br/>private endpoint"]
    C2["관리형 노드그룹"]
    C3["OIDC 공급자"]
    C4["IRSA<br/>LB컨트롤러·EBS CSI·EFS CSI"]
    C5["애드온<br/>vpc-cni·coredns·kube-proxy"]
  end

  subgraph bs["부트스트랩 — 관리형 Argo CD"]
    B1["eksctl capability<br/>ARGOCD"]
    B2["kubectl apply<br/>cluster secret · AppProject · root-app"]
  end

  subgraph mf["매니페스트 — ArgoCD"]
    M0["External Secrets<br/>Operator"]
    M1["Gateway API CRD"]
    M2["AWS LB 컨트롤러"]
    M3["Gateway · HTTPRoute"]
    M4["StorageClass<br/>gp3 · efs"]
    M5["앱 Deployment ×8"]
    M6["데이터 적재 Job"]
  end

  C1 --> C2 --> C3 --> C4 --> C5
  C5 --> B1 --> B2
  B2 --> M0
  B2 --> M1 --> M2 --> M3
  M2 --> M4 --> M5 --> M6
  M0 --> M5
```

### eksctl 로 갈 때 주의사항

**서브넷 태그는 테라폼이 붙인다.** eksctl 에 기존 서브넷을 넘기면 **태그를 추가하지
않는다.** 없으면 LB 컨트롤러가 서브넷을 못 찾고, **클러스터를 다 만든 뒤 Gateway 가
안 뜨는 형태로** 드러난다.

```hcl
public   "kubernetes.io/role/elb"          = "1"
private  "kubernetes.io/role/internal-elb" = "1"
```

**프라이빗이면 VPC 엔드포인트도 테라폼 몫이다.**

```yaml
privateCluster:
  enabled: true
  skipEndpointCreation: true    # 테라폼이 이미 만들었다
```

```
ec2  ecr.api  ecr.dkr  s3(gateway)  logs  sts  elasticloadbalancing  autoscaling
```

빠뜨리면 노드는 조인되는데 **이미지 풀이나 로그 전송에서 걸린다.**

**삭제는 정확히 역순이다.**

```
매니페스트 삭제 (Gateway → ALB 회수)  →  eksctl delete cluster  →  terraform destroy
```

ALB 가 살아 있는 채로 서브넷을 지우면 테라폼이 오래 매달린 뒤 실패한다.

### Gateway API

- **AWS LB 컨트롤러 v2.13 이상**이라야 Gateway API 를 받는다
- **CRD 를 따로 설치**한다. 쿠버네티스에 내장돼 있지 않다
- 인증서·스킴 같은 ALB 고유 설정은 **`LoadBalancerConfiguration` CRD** 로 붙인다
- 네임스페이스를 넘는 라우팅은 **`ReferenceGrant`** 가 필요하다

### 노드 그룹

> **2026-09-03 이후 바뀌었다.** eksctl 관리형 노드그룹은 `system` 하나뿐이고,
> `general`·`ai` 는 **Karpenter NodePool** 이 만든다. 아래 표는 워크로드 배치의
> 근거로 읽는다 — 그룹 이름과 라벨은 그대로 쓰인다.

| 그룹 | 타입 | 만드는 주체 | 워크로드 |
|---|---|---|---|
| `system` | `t3.medium` 1~2 | eksctl | Karpenter·CoreDNS·ArgoCD·LB 컨트롤러 |
| `general` | `t3.small`~`large` | **Karpenter** | frontend, spring-boot, 경량 API 4개, ArangoDB |
| `ai` | `c6i.xlarge` | **Karpenter** | xraygraph — **CPU 전부 + 1.4GB** |

`xraygraph` 가 CPU 를 다 쓰는 동안 프론트가 같은 노드에 있으면 화면 응답이 같이
느려진다. **taint/toleration 으로 가른다** — 사이징 근거는 §2.1.

**Karpenter 가 `system` 을 못 만든다.** 자기가 그 위에 떠 있어야 하기 때문이다.
그래서 관리형 노드그룹 하나가 남는다.

---

## 4. 데이터 저장소

```mermaid
flowchart LR
  subgraph app["애플리케이션"]
    SB["spring-boot"]
    RX["prescription-api"]
    XR["xraygraph"]
    VA["validation-agent"]
    FL["flask-radiology<br/>(대체 엔진)"]
  end

  RDS[("RDS MySQL<br/>disease 50,941<br/>diagnose 505,954<br/>환자·진료 이력")]
  ARG[("ArangoDB · EBS<br/>bitcomputer_graph 1,190방문<br/>xray_graph_db 202건")]
  EC[("ElastiCache<br/>세션·캐시")]
  MQ[("AmazonMQ<br/>검증 job")]
  EFS[("EFS · RWX<br/>images-storage")]
  S3[("S3<br/>로그 · X-ray")]

  SB --> RDS
  SB --> EC
  SB --> MQ
  SB --> EFS
  FL --> EFS
  MQ --> VA
  RX --> ARG
  XR --> ARG
  XR --> S3
```

| 저장소 | 담는 것 | 갱신 | 왜 이 선택인가 |
|---|---|---|---|
| **RDS MySQL** | 마스터 코드 + 환자·진료 이력 | 엑셀 → Job | 관리형 |
| **ArangoDB** (인클러스터+EBS) | 처방 그래프, X-ray 그래프 | 엑셀·CheXpert → Job | **AWS 관리형 등가물 없음** |
| **ElastiCache** | 세션·캐시 | — | 관리형 |
| **AmazonMQ** | 검증 job 큐 | — | `mq.m7g.medium` ×3, RabbitMQ 4.2 |
| **EFS** | 진료 업로드 원본 + flask 오버레이 | 운영 중 상시 | **RWX 필요** (§4.2) |
| **S3 · X-ray** | CheXpert 사례 산출물 + 질의 히트맵 | 적재 시 / 추론마다 | 무한 증가분을 라이프사이클로 만료 (§4.3) |
| **S3 · 로그** | 컨테이너 로그 | 상시 | 가장 쌈 |

### 4.2 EFS — 진료 업로드 원본과 오버레이

**실제 진료에서 올린 X-ray 다.** 아래 규약으로 쌓인다.

```
images/<radiologyRequestId>/original/<파일명>              Spring 이 업로드를 저장
images/<radiologyRequestId>/overlay/<파일명>_overlay.jpg   flask 가 히트맵을 얹어 저장
```

`original` 은 `RadiologyReportController` 가 업로드를 받아 쓰고, `overlay` 는
`flask-radiology` 가 자기 추론 결과를 얹어 만든다.

**세 곳이 쓴다.**

```
쓰기   Spring ImageStorageUtil          original/
쓰기   flask-radiology                  overlay/
서빙   Spring WebMvcConfig /images/**   브라우저에 정적 서빙
```

**EBS 로는 안 된다** — Spring 과 flask 가 같은 디렉터리를 각자 쓰므로
ReadWriteMany 가 필요하다. `RADIOLOGY_ENGINE=xray` 인 지금은 flask 가 호출되지
않아 실제로는 Spring 혼자 쓰지만, **flask 를 켜는 순간 조용히 깨진다.**

**S3 로 가려면 세 곳을 동시에 고쳐야 하고** 그중 하나가 브라우저가 직접 보는 정적
서빙이다. 배포와 코드 변경을 한 번에 묶으면 문제가 났을 때 원인이 둘로 갈린다.

**용량이 근거를 완성한다** — X-ray 원본 1장 46KB, 로컬 `storage/` 전체가 471파일
109MB 다. 단가가 10배여도 이 규모에서는 절대 금액 차이가 무의미하다.

> 뒤집을 조건: 업로드가 수십 GB 를 넘거나 정적 서빙을 CloudFront 로 옮길 때.

### 4.3 S3 · X-ray — 적재 산출물과 질의 히트맵

**EFS 와 담는 것이 완전히 다르다.** 이쪽은 `xraygraph` 의 `storage/` 다.

| 종류 | 접두사 | 언제 생기나 | 실측 |
|---|---|---|---|
| 사례 원본 | `case_*` | 적재 시 1회 | 471개 · 26MB |
| 재구성 출력 | `case_*` | 적재 시 1회 | 471개 · 19MB |
| 히트맵 | `case_*` | 적재 시 1회 | 471개 · 65MB |
| **질의 히트맵** | `query_case_*` | **추론할 때마다 1개** | 누적 |

**질의 히트맵이 무한히 쌓인다.** 추론 한 번에 파일 하나다. 로컬에서 오늘 17번
돌려 17개가 생겼다. 운영에서는 정리 정책이 필요하고, **S3 라이프사이클로 자동
만료시킬 수 있다는 것이 EBS 대신 S3 를 쓸 실질 근거다.**

**브라우저가 이 파일을 직접 읽는다**(§1.1). 그래서 이관이 두 단계로 갈린다.

```
1단계   적재 산출물만 S3 에 백업 (재적재에 4.5분 걸리므로 보관 가치가 있다)
        질의 히트맵은 EBS 에 두고 /storage/* HTTPRoute 로 서빙

2단계   히트맵을 S3 에 직접 쓰고 CloudFront 가 서빙
        라이프사이클로 query_* 자동 만료
        xraygraph 의 StaticFiles 마운트와 /storage/* 라우트를 함께 제거
```

`images-storage` 때와 같은 이유로 나눈다 — **배포와 코드 변경을 한 번에 묶지
않는다.**

### 4.4 SQUID 로더 — initContainer 로 넣는다

지금은 `xraygraph` 가 `radiology-legacy` 디렉터리를 바인드 마운트해 읽는다.
K8s 에는 그런 마운트가 없다.

> **예전에는 여기에 S3 설계가 있었다.** `models/squid_exp1_256_mask/model.pth` 를
> S3 에 두고 IRSA 로 받아 체크섬을 검증한다는 내용이었다. **틀렸다** — 저장소에
> `.pth` 가 하나도 없다. 그 디렉터리는 가중치가 아니라 **모델 정의 코드**(`config.py`,
> `squid.py` 등 32KB)이고, 이미 `flask-radiology` 이미지 안에 들어 있다.
> [14-poc-findings.md](14-poc-findings.md) §1

```
flask-radiology 이미지  /app/AI_BackEnd
       │  initContainer — cp -r. S3 도 IRSA 도 필요 없다
       ▼
   emptyDir /weights
       │
       ▼
  xraygraph   SQUID_MODEL_DIR=/weights/squid_exp1_256_mask
```

```yaml
initContainers:
  - name: squid-loader
    image: <registry>/flask-radiology:<tag>
    command: ["sh", "-c", "cp -r /app/AI_BackEnd/. /weights/"]
```

**부모 디렉터리째 넣는다.** 로더가 `SQUID_MODEL_DIR` 의 *부모* 를 AI_BackEnd
루트로 보고 거기서 `config.py` 와 `model_loader.py` 를 강제로 로드한다. 가중치
디렉터리만 넣으면 `AI_BackEnd/config.py not found` 로 깨진다.

**체크섬 검증은 필요 없다.** 검증할 가중치 파일이 없고, 로더 코드는 이미지
태그가 곧 버전이다.

**업로드는 CI 가 한다.** `services/radiology-legacy/squid_exp1_256_mask/**` 가
바뀌면 S3 에 올리고 매니페스트의 기대 해시를 갱신한다.

### 4.5 백업 — AWS Backup

```
RDS          자동 백업 7일        관리형
ArangoDB     AWS Backup 7일       EBS 볼륨 스냅샷
```

**ArangoDB 만 손이 간다.** 인클러스터 + EBS 라 관리형 자동 백업이 없다.

**볼륨 ID 를 테라폼이 모른다는 것이 설계를 정한다.** PVC 가 동적으로 만들기
때문이다. 그래서 **태그로 선택**한다.

```
StorageClass   tagSpecification 으로 볼륨에 backup=arangodb 를 붙인다
AWS Backup     그 태그를 selection 조건으로 쓴다
```

StorageClass 쪽 태그를 빠뜨리면 **백업 계획은 만들어지는데 대상이 0건**이 된다 —
콘솔에서 계획이 초록으로 보이므로 복원할 때까지 모른다.

> **EBS 스냅샷은 crash-consistent 다.** 애플리케이션 일관성은 보장되지 않는다.
> ArangoDB 는 WAL 이 있어 대부분 복구되지만, **복원을 한 번은 실제로 해 봐야
> 한다.** 재해 복구는 그날 처음 시험해 보는 절차가 되어서는 안 된다.
>
> 더 확실히 하려면 `arangodump` 를 주기적으로 S3 에 넣는다. 그건 논리 백업이라
> 애플리케이션 일관성이 있다.

**무엇이 복구되고 무엇이 안 되는지 구분해 둔다.**

| | 복구 경로 |
|---|---|
| 처방 그래프 원본 | 엑셀 → ETL 재적재 (4.5분) |
| 합성 케이스 | 스크립트 재실행 (결정론적) |
| X-ray 코퍼스 | CheXpert 재시드 (4.5분) |
| **운영 중 쌓인 피드백 이력** | **백업뿐이다** |

앞의 셋은 백업이 없어도 되살아난다. **마지막 하나 때문에 백업이 필요하다.**

### EBS 를 미리 만들지 않는다

정적 PV 로 미리 만든 볼륨을 물리면 파드가 그 AZ·그 노드에 못 박히고, 테라폼이 볼륨
생명주기를 K8s 가 바인딩을 각각 쥐어 서로 싸운다. **PVC 동적 프로비저닝**으로 간다.

ArangoDB 는 EBS 가 AZ 에 묶이므로 `topology.kubernetes.io/zone` 어피니티와
`WaitForFirstConsumer` 바인딩을 함께 쓴다.

### 갱신이 필요한 저장소 셋

| 대상 | 출처 | 트리거 |
|---|---|---|
| RDS `disease`/`diagnose` | 엑셀 2개 | 엑셀 푸시 |
| ArangoDB `bitcomputer_graph` | 엑셀 + 합성 케이스 | 엑셀 푸시 |
| ArangoDB `xray_graph_db` | CheXpert 202건 | 모델·마스크 변경 시 |

**`import_to_arango.py` 는 기본이 truncate 다.** 원본 적재 후 `--append` 로 합성
케이스를 다시 넣어야 한다. 순서가 뒤바뀌면 합성 120건이 사라진다.

**Job 은 끝나고 건수를 검증해야 한다.** 적재는 "성공"이라 말하면서 내용이 틀릴 수
있다.

---

## 5. CI / CD

```mermaid
flowchart TB
  DEV["개발자"]

  subgraph r1["bitcomputer-emr (앱)"]
    A1["테스트 · 빌드"]
    A2["레지스트리 push<br/>sha-a1b2c3d"]
    A3["매니페스트 태그 bump"]
  end

  subgraph r2["bitcomputer-gitops (매니페스트)"]
    G1["kustomize build<br/>kubeconform 검증만"]
  end

  subgraph r3["bitcomputer-infra (테라폼)"]
    T1["plan"]
    T2["승인 게이트"]
    T3["apply"]
  end

  REG[("컨테이너 레지스트리")]
  ARGO["ArgoCD"]
  K8S["클러스터"]

  DEV -->|PR| r1
  DEV -->|PR| r3
  A1 --> A2 --> REG
  A2 --> A3 -->|커밋 1줄| r2
  r2 --> G1
  ARGO -->|pull · watch| r2
  ARGO --> K8S
  REG -->|이미지| K8S
  T1 --> T2 --> T3 -->|클러스터·네트워크| K8S
```

### 분리의 실체는 크리덴셜이다

| | 앱 파이프라인 | 인프라 파이프라인 | 매니페스트 |
|---|---|---|---|
| 트리거 | `main` push | `environments/**`, `modules/**` PR·merge | PR |
| 하는 일 | 테스트·빌드·push·태그 커밋 | plan → 승인 → apply | 검증만 |
| 권한 | 레지스트리 write, 매니페스트 write | AWS OIDC | 없음 |
| **못 하는 것** | **클러스터 접근 불가** | **레지스트리 접근 불가** | **apply 불가** |
| 빈도 | 하루 수십 번 | 주 1~2회 | PR마다 |

**두 파이프라인은 서로를 호출하지 않는다.** 연결 고리는 둘뿐이다 — 앱 CI 가
매니페스트 레포에 남기는 **커밋 하나**, 그리고 ArgoCD 의 **pull**.

앱 CI 는 클러스터로 push 하지 않는다. **그래서 앱 CI 에 클러스터 크리덴셜이 아예
존재하지 않는다.**

### 경로 → 이미지 매핑이 1:1 이 아니다

일반적인 `services/<name>` = 이미지 하나 전제가 **우리에게는 맞지 않는다.**

| 경로 | 이미지 |
|---|---|
| `services/prescription` | **prescription-api, certificate-api** ← 둘 |
| `services/validation-agent` | validation-agent |
| `services/llm-gateway` | llm-gateway |
| `services/xray-rag` | xraygraph |
| `services/radiology-legacy` | flask-radiology |
| `apps/api` | spring-boot |
| `apps/web` | frontend |

**매핑을 명시적으로 두지 않으면 `certificate-api` 가 조용히 낡는다.** 실제로 커밋
11개 뒤진 채 healthy 로 돌던 적이 있다.

### 태그 전략

```
sha-a1b2c3d   배포용 불변 태그. 매니페스트가 참조하는 유일한 것
main          사람이 최신 확인용. 배포에 쓰지 않음
latest        만들지 않는다
```

`latest` 를 쓰면 ArgoCD 가 "동기화됨"이라 하는데 파드는 다른 이미지인 상황이 나온다.
**불변 태그를 쓰면 `Docs/08` 의 낡은 이미지 판별이 필요 없어진다** — 태그가 곧
커밋이다.

**태그 갱신은 CI 커밋으로 한다.** Argo Image Updater 가 아니라 앱 CI 가 매니페스트
레포에 커밋한다.

> **대상이 바뀌었다.** kustomize 를 걷어내고 Helm 으로 갔으므로 CI 가 고치는 것은
> `kustomization.yaml` 이 아니라 **`envs/prod/values.yaml` 의 이미지 태그**다.
> ArgoCD 는 multi-source 로 ECR 의 차트와 이 git values 를 함께 본다.

```
장점   git 이력이 곧 배포 이력이다. 누가 언제 무엇을 올렸는지 남는다
대가   앱 CI 가 매니페스트 레포 write 권한을 갖는다 (fine-grained PAT, 그 레포 한정)
```

`dev` 오버레이만 자동 bump 하고 **`prod` 는 PR 로 프로모션**한다. 그러면 ArgoCD
자동 동기화를 켜 두어도 `prod` 가 멋대로 바뀌지 않는다.

### 데이터 적재도 GitOps 로 돈다

**CI 에 클러스터 크리덴셜을 주지 않으면서** 엑셀 변경을 반영하는 방법이다.

```mermaid
flowchart LR
  X["엑셀 푸시"] --> E1["ETL 실행<br/>graph_normalize.py"]
  E1 --> E2["etl 이미지 빌드<br/>CSV 포함 · sha 태그"]
  E2 --> E3["Job 매니페스트 bump<br/>name: etl-load-sha7"]
  E3 --> A["ArgoCD sync"]
  A --> J["Job 실행<br/>import_to_arango.py"]
  J --> V["건수 검증<br/>다르면 실패"]
```

**Job 이름에 이미지 태그(sha)를 넣는다.** 그래야 데이터가 바뀔 때만 새 Job 객체가
생기고 ArgoCD 가 한 번만 실행한다.

> **PostSync 훅은 쓰지 않는다(2026-09-04).** 관리형 Argo CD 는 sync 타임아웃이
> 120초로 고정이고 훅 Job 은 그 안에 끝나야 한다. 적재는 몇 분이 걸리므로 훅이면
> sync 가 실패로 찍힌다. 일반 Job + `sync-wave: "5"` 로 두면 Argo CD 는 객체를
> 만들기만 하고 완료를 기다리지 않는다. `ttlSecondsAfterFinished` 도 두지 않는다 -
> TTL 로 Job 이 사라지면 Argo CD 가 OutOfSync 로 보고 다시 만든다(재적재).

### 레지스트리 — ECR + Artifact Registry

**각 클러스터가 자기 클라우드에서 당긴다.**

```
CI --OIDC--> ECR (ap-northeast-2)      EKS 가 당긴다
CI --WIF---> Artifact Registry (GCP)   DR 이 당긴다
```

> 예전에는 GHCR 하나였다 — "AWS 와 GCP 가 같은 이미지를 당기니 중립 레지스트리
> 하나가 낫다". **pull 경로를 따져 보니 뒤집혔다.**

**GHCR 을 pull 경로에서 뺀 이유 넷.**

```
private cluster   ghcr.io 는 공용 인터넷이라 NAT 를 탄다. ECR 은 VPC 엔드포인트로 끝난다
자격증명 수명      ECR 은 노드 IAM role. GHCR 은 장수명 PAT + imagePullSecret
장애 도메인       GitHub 이 죽으면 새 노드·재시작·스케일업이 죽는다 (= 복구 동작 자체)
스캔·수명주기      ECR 은 scan-on-push 와 lifecycle policy 를 쓸 수 있다 (아직 안 켬)
```

`xraygraph` 가 torch 를 물고 있어 2.3GB 다. 노드 스케일업마다 그 크기가 NAT 를
지난다 — **격리하려고 private cluster 를 골라 놓고 이미지는 밖에서 당기는** 모양이
된다.

**ECR 하나로도 안 된다.** AWS 장애로 DR 을 트리거했는데 이미지를 AWS 에서 당기는
꼴이 되기 때문이다. 그래서 둘이다.

대가는 **인증 셋업 두 벌**(AWS OIDC + GCP WIF)과 스토리지 이중화다. AWS OIDC 는
인프라 CI 때문에 어차피 만드므로 **순증은 GCP WIF 하나다.**

> **스캔은 레지스트리 단위 enhanced continuous scan 이다(2026-09-04).**
> `00-bootstrap/60-ecr-scanning.tf` 가 Inspector 지속 스캔을 켠다. 저장소마다
> `image_scanning_configuration` 을 두지 않는 이유는 그것이 push 시점 한 번뿐이라
> 이미 올라간 미러 이미지의 새 CVE 를 못 잡기 때문이다.

### 미러 이미지의 업스트림 패치 — 2026-09-04 확정

NAT 가 없으므로 Karpenter·external-secrets·LB 컨트롤러·metrics-server·ArangoDB
이미지를 `emr/mirror/*` 로 미러링한다(그래서 ECR 이 7개가 아니라 16개다). **미러는
업스트림 패치를 자동으로 따라오지 않는다.** 그래서 이렇게 정했다.

```
갱신 책임       bitcomputer-gitops 레포 소유
갱신 주기       월 1회 점검 + 보안 공지(CVE) 시 즉시
낡음 감지       ECR enhanced continuous scan(Inspector). 새 CVE 가 나오면 콘솔·Inspector 에 뜬다
버전 관리       scripts/mirror-images.sh 상단 변수 한 곳.
                scripts/check-mirror-versions.sh 가 argocd/platform-*.yaml 의
                targetRevision·image.tag 와 대조하고 chart.yml CI 에서 돈다
```

**태그가 IMMUTABLE 이라 같은 태그로 덮어쓸 수 없다.** 갱신은 두 단계다 - 스크립트
변수를 올려 미러를 밀고, `argocd/platform-*.yaml` 을 같은 버전으로 올린다. 어느
한쪽만 올리면 CI 대조가 실패한다.

**ECR 로 가면서 `imagePullSecret` 배포가 통째로 사라졌다.** GHCR 이었다면 토큰을
Secrets Manager 에 두고 ESO 가 네임스페이스마다 `dockerconfigjson` 으로 뿌려야
했다.

> GHCR 을 버리지는 않는다. 개발자가 손으로 당길 때 편하고 레포와 같은 권한
> 모델이다. **다만 클러스터가 당기는 길에는 두지 않는다.**

### 5.1 CI 쪽 시크릿

| 레포 | 필요한 것 | 방식 |
|---|---|---|
| 앱 | ECR push | **AWS OIDC — 시크릿 없음** |
| 앱 | Artifact Registry push | **GCP Workload Identity Federation — 시크릿 없음** |
| 앱 | 매니페스트 write | fine-grained PAT (`GITOPS_TOKEN`), 그 레포 한정 |
| 인프라 | AWS | **OIDC — 시크릿 없음** |
| 매니페스트 | 없음 | 관리형 Argo CD 가 CodeConnections 로 읽는다. 레포 시크릿 없음 |

**장수명 클라우드 키가 한 곳도 없다.** 이것이 이 구성의 핵심이다.

### 5.2 런타임 시크릿 — External Secrets Operator

```
Secrets Manager
   │  ClusterSecretStore (IRSA — 정적 키 없음)
   ▼
ExternalSecret  →  K8s Secret  →  파드 envFrom
```

**이 선택의 근거는 하나다 — 이 앱들은 전부 환경변수로 설정을 읽는다.** `.env` 37개
키가 전부 그렇다.

| | 코드 수정 | 방식 |
|---|---|---|
| **ESO** | **없음** | Secret 을 만들어 `envFrom` 으로 주입 |
| Secrets Store CSI | 필요 | 파일 마운트. 환경변수로 쓰려면 결국 Secret 을 또 만든다 |
| IRSA + SDK 직접 | **8개 서비스 전부** | 앱이 기동 때 조회 |

CSI 드라이버도 `secretObjects` 로 K8s Secret 을 만들 수 있는데, **그러면 ESO 와
같은 일을 부품 하나 더 얹어서 하는 셈**이다.

> **회전에는 재시작이 필요하다.** ESO 가 K8s Secret 은 갱신하지만 **파드의
> 환경변수는 안 바뀐다** — 환경변수는 컨테이너 기동 시점에 고정된다. 자동화하려면
> `stakater/Reloader` 를 얹는다. 지금 규모에서는 수동 롤링 재시작으로 충분하다.

### 5.3 ArgoCD 부트스트랩 — 관리형 Argo CD(EKS Capability)

**ArgoCD 가 매니페스트를 배포하는데, ArgoCD 자신은 누가 설치하나.** 처음 설계는
helm 으로 한 번 설치하고 이후 자기 관리였다. **NAT 를 없애면서 이 답이 깨졌다** -
클러스터 안의 ArgoCD 는 GitHub 에 닿을 길이 없다(VPC 엔드포인트는 AWS 서비스에만
있다). 2026-09-04 에 **관리형 Argo CD(EKS Capability)** 로 바꿨다.

```
1. eksctl create cluster                          -f cluster-prod.yaml (privateCluster 모드)
2. terraform apply (47-argocd)                    capability 역할 · CodeConnections
3. eksctl create capability                       -f argocd-capability.yaml
4. kubectl apply -f bootstrap/*                   cluster secret · AppProject · root-app (Bastion 에서)
5. 이후 Argo CD 가 gitops 레포를 보고 전부 관리
```

**컨트롤 플레인이 Argo CD 를 돌린다.** 클러스터 안에 파드가 없으므로 ArgoCD·redis
이미지를 미러할 필요가 없고, 죽어도 우리가 복구하지 않는다.

**git 접근은 CodeConnections 다.** AWS Connector for GitHub 앱을 GitHub 조직에
설치하고 콘솔에서 연결을 승인하면 Argo CD 는
`https://codeconnections.<region>.amazonaws.com/git-http/.../bitcomputer-gitops.git`
으로 레포를 읽는다. 토큰·deploy key 가 없다.

**ECR 은 capability 역할이다.** 역할에 `AmazonEC2ContainerRegistryPullOnly` 를
붙이면 OCI 차트를 repo secret 없이 당긴다. 12시간 토큰을 갱신하던 CronJob 이
사라졌다.

**제약 셋을 설계가 따른다.**

```
sync 타임아웃 120초 고정     적재 Job 을 PostSync 훅에서 일반 Job + sync-wave 로 바꿨다
destination 은 클러스터 ARN   kubernetes.default.svc 대신 cluster secret(in-cluster) 을 먼저 만든다
Application 은 argocd ns 만  AppProject 에 sourceNamespaces: [argocd] 가 필요하다
```

UI 는 Identity Center 로 들어간다. 계정에 Identity Center 인스턴스가 아직 없다(미결).

---

## 6. 적용 순서

```mermaid
flowchart LR
  P1["1 · 테라폼 1차<br/>네트워크 · SG · 데이터"] --> P2["2 · eksctl<br/>클러스터 · IRSA · 애드온"]
  P2 --> P3["3 · 관리형 Argo CD<br/>capability + bootstrap/*"]
  P3 --> P4["4 · ArgoCD<br/>ESO · LB컨트롤러 · Gateway → ALB"]
  P4 --> P5["5 · 테라폼 2차<br/>CloudFront + VPC origin"]
```

**5가 4에 의존한다.** CloudFront 오리진에 ALB 가 필요한데 그것은 Gateway 가 만든다.
한 번에 `terraform apply` 하면 실패한다.

3단계는 capability 생성과 `bootstrap/*` 적용 한 번뿐이다. 그 뒤로는 Argo CD 가
전부 git 에서 가져간다(§5.3).

---

## 7. 확인 체크리스트

배포 전에 이것들이 참인지 본다.

- [ ] 앱 워크플로에 `kubectl` / `kubeconfig` / `configure-aws-credentials` 가 없다
- [ ] 인프라 워크플로에 `docker` / 레지스트리 로그인이 없다
- [ ] 인프라 apply 가 깨진 상태에서 앱 빌드가 정상적으로 돈다
- [ ] 두 워크플로가 dispatch 로 서로를 트리거하지 않는다
- [ ] GitHub Secrets 에 장수명 클라우드 액세스 키가 0개다
- [ ] 서브넷에 EKS 태그가 붙어 있다
- [ ] 적재 Job 과 런타임 파드가 **같은 ConfigMap** 을 본다
- [ ] `latest` 태그를 참조하는 매니페스트가 없다
- [ ] StorageClass 가 붙이는 태그와 AWS Backup selection 조건이 같다
- [ ] **복원을 한 번 해 봤다** — 백업 계획이 초록인 것과 복원되는 것은 다르다

마지막에서 두 번째가 우리 고유 항목이다. `USE_PSPNET_ROI` 가 코드와 compose 양쪽에
기본값을 갖는데 적재 스크립트는 호스트에서 돌아 compose 를 거치지 않았고, 그 결과
**저장 코퍼스와 질의가 서로 다른 기준 위에 놓였는데 양쪽 다 정상으로 보였다.**
K8s 에서 ConfigMap 과 코드 기본값 사이에 같은 함정이 재발한다.

---

## 8. 아직 열린 것

**설계 판단은 남지 않았다.**

**웹으로 확인해 닫은 것 넷.**

| 항목 | 결과 |
|---|---|
| CloudFront VPC origin 의 서울 지원 | **지원됨.** AZ 예외 없음 (§1.1) |
| AmazonMQ 클러스터 최소 사양 | `mq.m7g.medium` × 3 |
| AmazonMQ 엔진 버전 | **4.2** — `m7g` 에서만 지원. 3.13 은 t3/m5/m7g |
| NAT 개수 | **질문이 사라졌다.** PoC 에서 NAT 자체를 없앴다 |

`mq.t3.micro` 는 이미 **신규 생성이 막혔고 지원 종료가 2026-10-01** 이다. 클러스터도
지원하지 않으므로 선택지에 없다.

`c6i.xlarge` 는 `a`·`b`·`c` 전부에서 쓸 수 있음을 계정에서 확인했다.

**전부 정해진 것:** 리전·CIDR·AZ·환경(§2.0), 사이징·노드 개수(§2.1), NAT 제거(§2.0),
CloudFront VPC origin(§1.1), public 서브넷 제거(§1), RDS 소유권(§2),
SQUID 가중치 전달(§4.4), 백업(§4.5), 레지스트리·태그 갱신(§5), 시크릿 주입
기제(§5.2), ArgoCD 부트스트랩(§5.3).

**범위에서 뺀 것:** 모니터링·알람·옵저버빌리티(§2.2). 로그 수집용 S3 는 만들되
파이프라인은 나중이다.

설계에 남은 판단은 없다. 다음은 코드다.

### 이전 전에 고쳐야 할 코드

```
1. ImageStorageUtil / WebMvcConfig 경로 탐색 → image.storage.path 준수   ← 필수
2. SQUID 가중치를 S3 에 올리고 initContainer 로 받게 한다 (§4.4)
```

**프론트 쪽은 끝났다.** 빌드 인자 둘을 없애 AWS·GCP(DR)·로컬이 한 이미지를 쓴다 —
API 는 상대 경로로, AI 유무는 서버 503 문구로 대체했다. 헬스 경로도 `/api/health`
에서 `/healthz` 로 옮겼다. `/api/*` 는 ALB 가 Spring 으로 보내므로 그 아래 두면
프론트 상태를 묻는데 Spring 이 답한다.

그 대가로 **쿠버네티스 Service 이름을 `spring-boot` 으로 고정**해야 한다.
`next.config.ts` 의 rewrite 목적지가 그 이름이고, `rewrites()` 는 빌드 때 구워져
기동 값으로 못 바꾼다.

**1번이 위험하다.** `getProjectRoot()` 가 작업 디렉터리에서 `BitComputer` 폴더를
위로 훑어 찾고 못 찾으면 **현재 디렉터리에 만든다.** K8s 에서 다른 곳을 가리키면
예외가 아니라 **빈 디렉터리를 만들고 정상처럼 뜬다.**

---

## 9. 관련 문서

| 문서 | 내용 |
|---|---|
| [09-current-infrastructure.md](09-current-infrastructure.md) | 현재 구조 실측 |
| [10-aws-deployment-design.md](10-aws-deployment-design.md) | 이전 결정과 근거 |
| [07-runbook-data-loading.md](07-runbook-data-loading.md) | 적재 절차 |
| [08-runbook-container-images.md](08-runbook-container-images.md) | 이미지 빌드·배포 |

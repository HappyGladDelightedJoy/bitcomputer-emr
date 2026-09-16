FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

# OS deps for Pillow
# 베이스 이미지의 Debian 보안 갱신을 받는다. python 슬림 이미지의 perl-base 가
# CRITICAL(CVE-2026-13221 등, 수정판 5.40.1-6+deb13u1)로 잡혀 스캔 게이트가 막는다.
# 베이스 태그가 아직 재빌드되지 않아 여기서 올린다. 같은 레이어에서 apt 목록을 지운다.
RUN apt-get update && apt-get -y --no-install-recommends upgrade && apt-get install -y --no-install-recommends \
        libjpeg62-turbo zlib1g libpng16-16 \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt /app/requirements.txt
# 빌드 도구를 먼저 올린다.
#
# python:3.11-slim 에 딸려 오는 setuptools·wheel 이 낡아 Trivy 가 HIGH 로
# 잡는다(CVE-2026-23949 jaraco.context, CVE-2026-24049 wheel). 우리 코드와
# 무관한 베이스 이미지의 것인데, 수정 버전이 있으므로 스캔 게이트가 막는다.
#
# 같은 RUN 에 둔다. 레이어를 나누면 낡은 버전이 아래 레이어에 남아 스캐너가
# 그대로 잡는다.
RUN pip install --no-cache-dir --upgrade pip setuptools wheel  && pip install --no-cache-dir -r requirements.txt

# ImageNet DenseNet121 가중치를 **빌드 시점에** 이미지에 넣는다.
#
# torchvision 은 `densenet121(weights=IMAGENET1K_V1)` 첫 호출에서 가중치를
# download.pytorch.org 에서 받는다. 런타임 클러스터에는 NAT 가 없어 그 요청이
# 라우트 없이 매달리고, 첫 추론이 응답 없이 9분 넘게 걸렸다(2026-09-03 PoC).
# 시더 Job 은 NAT 를 지우기 전에 돌아 이 의존이 드러나지 않았다.
#
# TORCH_HOME 을 고정해 캐시 위치를 이미지 안으로 못박는다. 기본값(~/.cache/torch)은
# 실행 사용자·HOME 에 따라 달라져 "빌드 때 받았는데 런타임이 다른 곳을 본다" 가
# 생긴다. 코드 쪽(torch_embedding_model.py)은 이 캐시가 없으면 매달리지 않고
# 즉시 실패한다.
ENV TORCH_HOME=/app/.torch
RUN python -c "from torchvision.models import densenet121, DenseNet121_Weights; densenet121(weights=DenseNet121_Weights.IMAGENET1K_V1)" \
 && ls -l /app/.torch/hub/checkpoints/

COPY app /app/app
COPY scripts /app/scripts
COPY pytest.ini /app/pytest.ini

# CheXpert valid split (234장, 13MB). 코퍼스 적재 Job 이 쓴다.
#
# **심볼릭 링크가 아니라 실체가 들어가야 한다.** kagglehub 캐시의 train/valid 는
# 링크라, 그대로 옮기면 링크만 가고 이미지는 안 간다. 그 상태로 시더를 돌리면
# 234건이 전부 missing 인데 예전에는 성공으로 끝났다(2026-09-01 EKS PoC).
# 레포에는 `cp -rL` 로 실체를 넣어 두었다.
COPY data/chexpert /app/data/chexpert

ENV STORAGE_DIR=/app/storage
RUN mkdir -p /app/storage/images /app/storage/recon /app/storage/heatmaps

EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]

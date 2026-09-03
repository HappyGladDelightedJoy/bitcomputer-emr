FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

# OS deps for Pillow
RUN apt-get update && apt-get install -y --no-install-recommends \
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

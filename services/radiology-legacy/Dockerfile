FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app/AI_BackEnd

# 베이스 이미지의 Debian 보안 갱신을 받는다. python 슬림 이미지의 perl-base 가
# CRITICAL(CVE-2026-13221 등, 수정판 5.40.1-6+deb13u1)로 잡혀 스캔 게이트가 막는다.
# 베이스 태그가 아직 재빌드되지 않아 여기서 올린다. 같은 레이어에서 apt 목록을 지운다.
RUN apt-get update && apt-get -y --no-install-recommends upgrade && apt-get install -y --no-install-recommends \
        libglib2.0-0 libgl1 libgomp1 \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt /app/AI_BackEnd/requirements.txt
# 빌드 도구를 먼저 올린다.
#
# python:3.11-slim 에 딸려 오는 setuptools·wheel 이 낡아 Trivy 가 HIGH 로
# 잡는다(CVE-2026-23949 jaraco.context, CVE-2026-24049 wheel). 우리 코드와
# 무관한 베이스 이미지의 것인데, 수정 버전이 있으므로 스캔 게이트가 막는다.
#
# 같은 RUN 에 둔다. 레이어를 나누면 낡은 버전이 아래 레이어에 남아 스캐너가
# 그대로 잡는다.
RUN pip install --no-cache-dir --upgrade pip setuptools wheel  && pip install --no-cache-dir -r requirements.txt

COPY . /app/AI_BackEnd

# 가중치가 빠진 이미지는 겉으로 멀쩡히 뜨고 추론만 Mock 으로 떨어진다. 빌드에서 막는다.
# 로컬에서 빌드하려면 먼저 scripts/fetch-models.sh 로 가중치를 받는다.
RUN test -f /app/AI_BackEnd/squid_exp1_256_mask/model.pth \
 && test -f /app/AI_BackEnd/squid_exp1_256_mask/discriminator.pth \
 && test -f /app/AI_BackEnd/utils/CheXmask-Database-main/Weights/SegmentationModel/bestMSE.pt \
 || (echo "model weights missing from the build context; run scripts/fetch-models.sh" >&2; exit 1)
RUN mkdir -p /app/Back-End/BitComputer/images

EXPOSE 5000
CMD ["python", "app.py"]

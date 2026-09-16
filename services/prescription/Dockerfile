FROM python:3.11-slim

# 베이스 이미지의 Debian 보안 갱신을 받는다. python 슬림 이미지의 perl-base 가
# CRITICAL(CVE-2026-13221 등, 수정판 5.40.1-6+deb13u1)로 잡혀 스캔 게이트가 막는다.
# 베이스 태그가 아직 재빌드되지 않아 여기서 올린다. 같은 레이어에서 apt 목록을 지운다.
RUN apt-get update && apt-get -y --no-install-recommends upgrade && rm -rf /var/lib/apt/lists/*

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app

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

COPY . /app

EXPOSE 5001 8001
CMD ["python", "-m", "uvicorn", "certificate_api:app", "--host", "0.0.0.0", "--port", "5001"]

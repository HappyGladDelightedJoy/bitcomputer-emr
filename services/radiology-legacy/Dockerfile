FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

WORKDIR /app/AI_BackEnd

RUN apt-get update && apt-get install -y --no-install-recommends \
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
RUN mkdir -p /app/Back-End/BitComputer/images

EXPOSE 5000
CMD ["python", "app.py"]

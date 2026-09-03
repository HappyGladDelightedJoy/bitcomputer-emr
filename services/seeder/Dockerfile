# 일회성 데이터 적재 이미지.
#
# RDS 마스터 코드와 ArangoDB 처방 그래프를 넣는다. X-ray 코퍼스는 임베딩 계산에
# torch 모델이 필요하므로 여기가 아니라 xraygraph 이미지에서 돈다.
#
# **원본 데이터를 이미지에 넣는다.** xlsx 원본만 담고 CSV 는 실행 중에 만든다 -
# 생성된 CSV 는 65MB 인데 원본 xlsx 는 16MB 다.
FROM python:3.12-slim

# mysql 클라이언트가 필요하다. import_master_codes.py 는 파이썬 드라이버가 아니라
# `mysql` 바이너리에 옵션 파일을 물려 실행한다.
RUN apt-get update \
 && apt-get install -y --no-install-recommends default-mysql-client \
 && rm -rf /var/lib/apt/lists/*

# RDS 의 CA 번들. Debian 의 default-mysql-client 는 MariaDB 클라이언트이고,
# 이 계열은 서버 인증서를 기본으로 검증한다. RDS 인증서는 Amazon 자체 CA 로
# 서명돼 있어 시스템 신뢰 저장소에 없다 - 번들을 안 주면 적재 Job 이
#   ERROR 2026 (HY000): TLS/SSL error: self-signed certificate in certificate chain
# 으로 죽는다(2026-09-03 EKS PoC). 검증을 끄는 대신 CA 를 준다. 로컬 compose 의
# 평문 MySQL 은 MYSQL_SSL_CA 를 비워 두면 그대로 붙는다(seed.sh 참조).
ADD https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem /etc/ssl/rds/global-bundle.pem
ENV MYSQL_SSL_CA=/etc/ssl/rds/global-bundle.pem

WORKDIR /seed

COPY services/seeder/requirements.txt ./requirements.txt
RUN pip install --no-cache-dir -r requirements.txt

# 마스터 코드: 스크립트와 원본 엑셀
COPY apps/api/scripts/ ./master/scripts/
COPY apps/api/상병코드.xlsx apps/api/처방코드.xlsx ./master/

# 그래프 ETL: 코드와 원본 엑셀
COPY packages/graph-etl/ ./graph/

COPY services/seeder/seed.sh ./seed.sh
RUN chmod +x ./seed.sh

ENTRYPOINT ["/seed/seed.sh"]

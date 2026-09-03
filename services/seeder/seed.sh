#!/usr/bin/env bash
#
# 일회성 적재. Job 으로 한 번 돌리고 끝낸다.
#
# **멱등이다.** 이미 들어 있으면 건너뛰고 0 으로 끝난다. 그래서 ArgoCD 가
# 재동기화하거나 Job 이 재시도돼도 안전하다.
#
# **부분 적재는 실패로 끝낸다.** "조금 들어갔다" 를 성공으로 보고하면 화면은
# 도는데 데이터가 비는 상태가 만들어진다. 2026-09-02 GCP PoC 에서 상병 마스터가
# 6.5%만 들어간 채 종료 코드 0 으로 끝난 적이 있다.
#
# 필요한 환경변수:
#   MYSQL_HOST MYSQL_PORT MYSQL_DATABASE MYSQL_USER MYSQL_PASSWORD
#   ARANGO_HOST ARANGO_PORT ARANGO_USER ARANGO_PASSWORD   (SEED_GRAPH=1 일 때)
#
# 스위치:
#   SEED_MASTER=1  RDS 마스터 코드 (기본 1)
#   SEED_GRAPH=1   ArangoDB 처방 그래프 (기본 1). DR 은 0 으로 끈다.
#   SEED_FORCE=1   이미 있어도 다시 넣는다
set -euo pipefail

SEED_MASTER="${SEED_MASTER:-1}"
SEED_GRAPH="${SEED_GRAPH:-1}"
SEED_FORCE="${SEED_FORCE:-0}"

# 기준선. 원본 엑셀이 바뀌면 이 값도 바꾼다.
EXPECT_DISEASE=50941
EXPECT_DIAGNOSE=505954

# 그래프 방문 수. **엑셀 원본 1,070 + 합성 120 이다.**
#
# 합성 케이스를 빠뜨리면 1,070 도 그럴듯해 보여서 넘어가기 쉽다. 그런데 원본
# 그래프에는 상병이 9개(A15 C34 D50 E03 E11 E78 I10 J18 J90)뿐이라, 감기(J00)
# 처럼 흔한 상병을 고르면 코호트 후보가 언제나 0건이다. 화면에서는 "추천을
# 못 불러온다" 로 보인다(2026-09-02 EKS 재구축에서 실제로 겪었다).
#
# 그래서 "0보다 크다" 가 아니라 정확한 수로 검사한다.
EXPECT_VISITS=1190

log() { printf '[seed] %s\n' "$*"; }
die() { printf '[seed][fail] %s\n' "$*" >&2; exit 1; }

# MYSQL_SSL_CA 가 있으면 그 CA 로 서버를 검증하며 TLS 로 붙는다(RDS). 비어 있으면
# 옵션을 안 주어 평문 브로커(로컬 compose)도 그대로 붙는다.
mysql_q() {
  MYSQL_PWD="$MYSQL_PASSWORD" mysql \
    -h "$MYSQL_HOST" -P "${MYSQL_PORT:-3306}" -u "$MYSQL_USER" \
    ${MYSQL_SSL_CA:+--ssl-ca="$MYSQL_SSL_CA"} \
    --default-character-set=utf8mb4 -N -B -e "$1" "$MYSQL_DATABASE"
}

# ---------- 1. RDS 마스터 코드 ----------
if [ "$SEED_MASTER" = "1" ]; then
  log "RDS 마스터 코드"
  d=$(mysql_q "SELECT COUNT(*) FROM disease"   2>/dev/null || echo 0)
  x=$(mysql_q "SELECT COUNT(*) FROM diagnose"  2>/dev/null || echo 0)
  log "  현재 disease=$d diagnose=$x"

  if [ "$SEED_FORCE" != "1" ] && [ "$d" = "$EXPECT_DISEASE" ] && [ "$x" = "$EXPECT_DIAGNOSE" ]; then
    log "  이미 기준선과 일치 - 건너뛴다"
  else
    # 0 도 아니고 기준선도 아니면 부분 적재다. 덮어쓰기 전에 사람이 봐야 한다.
    if [ "$SEED_FORCE" != "1" ] && { { [ "$d" != "0" ] && [ "$d" != "$EXPECT_DISEASE" ]; } \
       || { [ "$x" != "0" ] && [ "$x" != "$EXPECT_DIAGNOSE" ]; }; }; then
      die "부분 적재 상태다 (disease=$d/$EXPECT_DISEASE diagnose=$x/$EXPECT_DIAGNOSE).
     원인을 확인하고 SEED_FORCE=1 로 다시 넣는다."
    fi
    ( cd /seed/master && python scripts/import_master_codes.py \
        --disease-xlsx  /seed/master/상병코드.xlsx \
        --diagnose-xlsx /seed/master/처방코드.xlsx \
        --mysql-mode local \
        --mysql-host "$MYSQL_HOST" --mysql-port "${MYSQL_PORT:-3306}" \
        --mysql-user "$MYSQL_USER" --mysql-password "$MYSQL_PASSWORD" \
        --mysql-database "$MYSQL_DATABASE" )

    d=$(mysql_q "SELECT COUNT(*) FROM disease")
    x=$(mysql_q "SELECT COUNT(*) FROM diagnose")
    log "  적재 후 disease=$d diagnose=$x"
    [ "$d" = "$EXPECT_DISEASE" ] || die "disease 가 $EXPECT_DISEASE 이 아니다 ($d)"
    [ "$x" = "$EXPECT_DIAGNOSE" ] || die "diagnose 가 $EXPECT_DIAGNOSE 이 아니다 ($x)"
  fi
  log "RDS 마스터 코드 완료"
fi

# ---------- 2. ArangoDB 처방 그래프 ----------
if [ "$SEED_GRAPH" = "1" ]; then
  log "ArangoDB 처방 그래프"
  export ARANGO_DATABASE="${ARANGO_DATABASE:-bitcomputer_graph}"

  n=$(python - <<'PY'
import os
from arango import ArangoClient
try:
    c = ArangoClient(hosts=f"http://{os.environ['ARANGO_HOST']}:{os.environ.get('ARANGO_PORT','8529')}")
    db = c.db(os.environ["ARANGO_DATABASE"],
              username=os.environ.get("ARANGO_USER", "root"),
              password=os.environ["ARANGO_PASSWORD"])
    print(db.collection("visits").count() if db.has_collection("visits") else 0)
except Exception:
    print(0)
PY
)
  log "  현재 visits=$n"

  if [ "$SEED_FORCE" != "1" ] && [ "$n" = "$EXPECT_VISITS" ]; then
    log "  이미 기준선과 일치 - 건너뛴다"
  else
    # 0 도 아니고 기준선도 아니면 부분 적재다. 마스터 코드와 같은 이유로
    # 덮어쓰기 전에 사람이 봐야 한다.
    if [ "$SEED_FORCE" != "1" ] && [ "$n" != "0" ]; then
      die "부분 적재 상태다 (visits=$n/$EXPECT_VISITS).
     합성 케이스가 빠졌으면 1070 이다. SEED_FORCE=1 로 다시 넣는다."
    fi

    # **두 단계다.** 엑셀 원본을 넣고, 그 위에 합성 케이스를 얹는다.
    #
    # 원본만 넣으면 상병이 9개뿐이라 흔한 상병의 추천이 언제나 0건이 된다.
    # 합성 방문은 `VISIT_SYN...` 으로 시작하고 `source="synthetic"` 를 달고
    # 있어 원본과 언제든 가려낼 수 있다.
    ( cd /seed/graph \
      && python graph_normalize.py \
      && python import_to_arango.py \
      && python make_synthetic_cases.py \
      && python import_to_arango.py --output-dir output_synthetic --append )

    n=$(python - <<'PY'
import os
from arango import ArangoClient
c = ArangoClient(hosts=f"http://{os.environ['ARANGO_HOST']}:{os.environ.get('ARANGO_PORT','8529')}")
db = c.db(os.environ["ARANGO_DATABASE"],
          username=os.environ.get("ARANGO_USER", "root"),
          password=os.environ["ARANGO_PASSWORD"])
v = db.collection("visits")
syn = db.aql.execute('FOR v IN visits FILTER v.source == "synthetic" COLLECT WITH COUNT INTO n RETURN n')
print(v.count(), next(iter(syn), 0))
PY
)
    total=${n% *}; syn=${n#* }
    log "  적재 후 visits=$total (합성 $syn)"
    [ "$total" = "$EXPECT_VISITS" ] || die "visits 가 $EXPECT_VISITS 이 아니다 ($total)"
    [ "$syn" -gt 0 ] || die "합성 케이스가 들어가지 않았다 - 흔한 상병의 추천이 0건이 된다"
  fi
  log "ArangoDB 처방 그래프 완료"
fi

log "전부 완료"

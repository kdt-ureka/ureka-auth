#!/usr/bin/env bash
# Docker 없이 로컬 PostgreSQL과 Redis를 테스트용 포트로 띄운다. 사용: scripts/test-env.sh start|stop|status
# 맥(Homebrew)과 리눅스(apt로 깔린 PostgreSQL) 둘 다에서 돌아간다.
# 테스트 DB는 pgvector 확장이 필요하다. 없으면 start가 설치 방법을 알려주고 멈춘다.
set -euo pipefail

PG_DATA="${UREKA_TEST_PGDATA:-/tmp/ureka-test-pg}"
PG_PORT=54329
REDIS_PORT=63799
DATABASES="ureka_auth_test ureka_content_test ureka_chat_test"

die() { printf '오류: %s\n' "$1" >&2; exit 1; }

# PostgreSQL 실행 파일이 있는 폴더를 찾는다. 맥은 Homebrew, 리눅스는 /usr/lib/postgresql 아래에 있다.
find_pg_bin() {
  local dir
  if command -v initdb >/dev/null 2>&1; then
    dirname "$(command -v initdb)"
    return
  fi
  for dir in $(ls -d "$(brew --prefix 2>/dev/null)"/opt/postgresql@*/bin 2>/dev/null | sort -V -r) \
             $(ls -d /opt/homebrew/opt/postgresql@*/bin /usr/local/opt/postgresql@*/bin 2>/dev/null | sort -V -r) \
             $(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V -r); do
    [ -x "$dir/initdb" ] && { echo "$dir"; return; }
  done
  die "PostgreSQL을 찾지 못했습니다. 맥은 'brew install postgresql@18 pgvector', 리눅스는 'apt install postgresql postgresql-18-pgvector'를 실행하세요"
}

PG_BIN="$(find_pg_bin)"

# 리눅스에서 root로 돌리면 postgres는 root로 못 띄운다. postgres 사용자로 넘긴다.
# 맥에서는 설치한 사용자가 그대로 주인이라 넘길 필요가 없다.
as_pg() {
  if [ "$(id -u)" = "0" ] && id postgres >/dev/null 2>&1; then
    su postgres -s /bin/bash -c "$1"
  else
    bash -c "$1"
  fi
}

# 맥에는 C.UTF-8 로케일이 없다. 있는 것을 고른다.
pick_locale() {
  if locale -a 2>/dev/null | grep -qx "C.UTF-8"; then echo "C.UTF-8"
  elif locale -a 2>/dev/null | grep -qix "en_US.UTF-8"; then echo "en_US.UTF-8"
  else echo "C"
  fi
}

ensure_redis() {
  command -v redis-server >/dev/null 2>&1 \
    || die "Redis를 찾지 못했습니다. 맥은 'brew install redis', 리눅스는 'apt install redis-server'를 실행하세요"
}

case "${1:-start}" in
  start)
    ensure_redis
    if [ ! -d "$PG_DATA" ]; then
      if [ "$(id -u)" = "0" ] && id postgres >/dev/null 2>&1; then
        install -d -o postgres -m 700 "$PG_DATA"
      else
        install -d -m 700 "$PG_DATA"
      fi
      as_pg "$PG_BIN/initdb -D '$PG_DATA' -A trust -U postgres -E UTF8 --locale=$(pick_locale) >/dev/null"
    fi
    as_pg "$PG_BIN/pg_ctl -D '$PG_DATA' -w -l '$PG_DATA/server.log' -o '-p $PG_PORT -k /tmp' start >/dev/null" || true

    for db in $DATABASES; do
      "$PG_BIN/psql" -h 127.0.0.1 -p $PG_PORT -U postgres -tAc "select 1 from pg_database where datname='$db'" | grep -q 1 \
        || "$PG_BIN/psql" -h 127.0.0.1 -p $PG_PORT -U postgres -c "create database $db" >/dev/null
    done

    # content의 Flyway V6이 vector 확장을 켠다. 확장이 없으면 테스트가 통째로 실패하므로 미리 확인한다.
    "$PG_BIN/psql" -h 127.0.0.1 -p $PG_PORT -U postgres -tAc \
      "select 1 from pg_available_extensions where name='vector'" | grep -q 1 \
      || die "pgvector 확장이 없습니다. 맥은 'brew install pgvector', 리눅스는 'apt install postgresql-18-pgvector'를 실행한 뒤 다시 시도하세요"

    redis-server --port $REDIS_PORT --save "" --appendonly no --daemonize yes >/dev/null
    printf 'PostgreSQL %s, Redis %s 준비 완료\n' "$PG_PORT" "$REDIS_PORT"
    ;;
  stop)
    as_pg "$PG_BIN/pg_ctl -D '$PG_DATA' -m fast stop >/dev/null" || true
    redis-cli -p $REDIS_PORT shutdown nosave >/dev/null 2>&1 || true
    printf '정리 완료\n'
    ;;
  status)
    "$PG_BIN/pg_isready" -h 127.0.0.1 -p $PG_PORT || true
    redis-cli -p $REDIS_PORT ping 2>/dev/null || printf 'Redis 응답 없음\n'
    ;;
  *)
    die "사용: scripts/test-env.sh start|stop|status"
    ;;
esac

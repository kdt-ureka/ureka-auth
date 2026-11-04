#!/usr/bin/env bash
# Docker 없이 로컬 PostgreSQL 16과 Redis를 테스트용 포트로 띄운다. 사용: scripts/test-env.sh start|stop
set -euo pipefail
PG_BIN=$(ls -d /usr/lib/postgresql/*/bin 2>/dev/null | sort -V | tail -1)
PG_DATA=/tmp/ureka-auth-pg
PG_PORT=54329
REDIS_PORT=63799
case "${1:-start}" in
  start)
    if [ ! -d "$PG_DATA" ]; then
      install -d -o postgres -m 700 "$PG_DATA"
      su postgres -s /bin/bash -c "$PG_BIN/initdb -D $PG_DATA -A trust -U postgres -E UTF8 --locale=C.UTF-8 >/dev/null"
    fi
    su postgres -s /bin/bash -c "$PG_BIN/pg_ctl -D $PG_DATA -w -l $PG_DATA/server.log -o '-p $PG_PORT -k /tmp' start >/dev/null" || true
    for db in ureka_auth_test ureka_content_test ureka_chat_test; do
      psql -h 127.0.0.1 -p $PG_PORT -U postgres -tAc "select 1 from pg_database where datname='$db'" | grep -q 1 \
        || psql -h 127.0.0.1 -p $PG_PORT -U postgres -c "create database $db" >/dev/null
    done
    redis-server --port $REDIS_PORT --save "" --appendonly no --daemonize yes >/dev/null
    ;;
  stop)
    su postgres -s /bin/bash -c "$PG_BIN/pg_ctl -D $PG_DATA -m fast stop >/dev/null" || true
    redis-cli -p $REDIS_PORT shutdown nosave >/dev/null 2>&1 || true
    ;;
esac

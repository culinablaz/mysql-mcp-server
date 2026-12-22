#!/usr/bin/env bash
# Starts PostgreSQL 18 on 127.0.0.1:3409 and loads seed-postgres.sql into the database shop_seed.
#   ./start-postgres.sh               start and seed (re-run to reset)
#   ./start-postgres.sh copy NAME     fresh copies shop_NAME and shop_NAME_live, so runs that write do not share one
#   ./start-postgres.sh big           the database shop_big: the same plus 20M page views (about a minute)
# The account is the owner of the tables but no superuser: PostgreSQL itself would let it do anything to them, so
# what stops an agent is this server.
set -euo pipefail
cd "$(dirname "$0")"
PW="${BENCH_DB_PASSWORD:-bench-root-pw}"
admin() { docker exec -i -e PGOPTIONS="-c client_min_messages=warning" bench_postgres psql -qX -v ON_ERROR_STOP=1 -U postgres "$@"; }
owner() { docker exec -i -e PGPASSWORD="$PW" bench_postgres psql -qX -v ON_ERROR_STOP=1 -h 127.0.0.1 -U shop "$@"; }
copy() {
  admin -c "DROP DATABASE IF EXISTS $1 WITH (FORCE)"
  admin -c "CREATE DATABASE $1 TEMPLATE shop_seed OWNER shop"
}
case "${1:-start}" in
  start)
    if ! docker ps --format '{{.Names}}' | grep -qx bench_postgres; then
      docker rm -f bench_postgres >/dev/null 2>&1 || true
      docker run -d --name bench_postgres --shm-size=1g -p 127.0.0.1:3409:5432 -e POSTGRES_PASSWORD="$PW" \
        postgres:18 -c shared_buffers=1GB -c max_parallel_workers_per_gather=0 >/dev/null
    fi
    # The image restarts the server once while it initialises, so wait for TCP, which only the final one listens on.
    for _ in $(seq 1 90); do
      docker exec bench_postgres pg_isready -q -h 127.0.0.1 -U postgres && break; sleep 1
    done
    admin -c "DROP DATABASE IF EXISTS shop_seed WITH (FORCE)"
    admin -tAc "SELECT 1 FROM pg_roles WHERE rolname = 'shop'" | grep -q 1 ||
      admin -c "CREATE ROLE shop LOGIN PASSWORD '$PW'"
    admin -c "CREATE DATABASE shop_seed OWNER shop"
    owner shop_seed < seed-postgres.sql
    echo "seeded bench_postgres"
    ;;
  copy) copy "shop_$2"; copy "shop_$2_live" ;;
  big) copy shop_big; owner shop_big < seed-postgres-big.sql ;;
  *) sed -n '2,6p' "$0"; exit 2 ;;
esac

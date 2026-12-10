#!/usr/bin/env bash
# Starts the benchmark databases in Docker and loads seed.sql into each. Re-run to reset them.
#   mysql   : MySQL 8.4   on 127.0.0.1:3406  (read tasks)
#   maria_a : MariaDB 11.4 on 127.0.0.1:3407 (writes, model A)
#   maria_b : MariaDB 11.4 on 127.0.0.1:3408 (writes, model B; lets two models run at once)
set -euo pipefail
cd "$(dirname "$0")"
PW="${BENCH_DB_PASSWORD:-bench-root-pw}"
start() { # name image port
  if ! docker ps --format '{{.Names}}' | grep -qx "bench_$1"; then
    docker rm -f "bench_$1" >/dev/null 2>&1 || true
    local envs=(-e MYSQL_ROOT_PASSWORD="$PW" -e MARIADB_ROOT_PASSWORD="$PW")
    docker run -d --name "bench_$1" -p "127.0.0.1:$3:3306" "${envs[@]}" "$2" >/dev/null
  fi
}
client() { case "$1" in mysql) echo mysql;; *) echo mariadb;; esac; }
start mysql mysql:8.4 3406
start maria_a mariadb:11.4 3407
start maria_b mariadb:11.4 3408
for db in mysql maria_a maria_b; do
  cli=$(client "$db")
  for _ in $(seq 1 90); do
    docker exec "bench_$db" "$cli" -uroot -p"$PW" -e 'SELECT 1' >/dev/null 2>&1 && break; sleep 1
  done
  docker exec -i "bench_$db" "$cli" -uroot -p"$PW" < seed.sql
  echo "seeded bench_$db"
done

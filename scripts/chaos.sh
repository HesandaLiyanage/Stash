#!/usr/bin/env bash
# This project owns only disposable test data. Never reuse a production project here.
set -euo pipefail
export COMPOSE_PROJECT_NAME=stashfault COMPOSE_FILE=deploy/docker-compose.yml:deploy/chaos.yml
mkdir -p results/raw
for seed in "$@"; do
  [[ $seed =~ ^[0-9]+$ ]]
  log=results/raw/chaos-$seed${RUN_LABEL:-}.log
  test ! -e "$log"
  docker compose down -v
  trap 'docker compose down -v -t 3' EXIT
  docker compose up --build -d
  for i in {1..60}; do
    if curl -fsS localhost:9000/metrics | grep -q 'stash_live_nodes 6'; then break; fi
    sleep 1
  done
  sleep 4
  (bash scripts/host.sh && python3 scripts/stash-chaos.py "$seed") >"$log" 2>&1
  tail -1 "$log"
done

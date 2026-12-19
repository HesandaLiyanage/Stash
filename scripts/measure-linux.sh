#!/usr/bin/env bash
# Run on one dedicated Linux Docker host. Each project is disposable.
set -euo pipefail
export PYTHONDONTWRITEBYTECODE=1
out=results/raw/bench
mkdir -p "$out" target
GOBIN="$PWD/target" go install github.com/minio/warp@v1.8.2
bash scripts/jmh.sh >"$out/jmh.log" 2>&1
export STASH_CODING_LOOP
STASH_CODING_LOOP=$(cat "$out/loop.txt")
python3 scripts/jmh-report.py
mvn -B -ntp -Dstash.codingLoop="$STASH_CODING_LOOP" -Dtest=ErasureCodecTest test | tee "$out/parity.log"
measure() (
  set -e
  source scripts/bench-env.sh "$1"
  trap 'docker compose down -v -t 2' EXIT
  python3 -u "scripts/$2.py" "$1" "${@:4}" 2>&1 | tee "$out/$1-$3.txt"
)
measure stash bench probe probe
bash scripts/build-minio.sh >"$out/build-minio.log" 2>&1
go version -m target/minio >"$out/minio-version.txt"
measure minio bench probe probe
for engine in stash minio; do
  for workload in small smallput mixed get put put1; do
    measure "$engine" bench "$workload" "$workload"
  done
done
measure plain bench small small
STASH_OVERRIDE=deploy/profile.yml measure stash profile profile
measure stash disk-bench disk refusal overhead catchup

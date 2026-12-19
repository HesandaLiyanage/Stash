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
# Build both jars on the host, then use the runtime stage of each revision.
export MEASURE_PREBUILT=1
for engine in stash plain; do
  (
    source scripts/bench-env.sh "$engine"
    tag=stash:dev
    if [[ "$engine" == plain ]]; then cd target/plain; tag=stash-plain:f7c3142; fi
    mvn -B -ntp package -DskipTests
    mkdir -p target/package
    cp target/stash.jar target/package/
    sed -n '/^# ---- Stage 2/,$p' Dockerfile | sed 's|--from=build /src/target/stash.jar|stash.jar|' >target/package/Dockerfile
    docker build -t "$tag" target/package
  ) 2>&1 | tee "$out/$engine-image.txt"
done
measure() (
  set -e
  source scripts/bench-env.sh "$1"
  trap 'docker compose down -v -t 2' EXIT
  python3 -u "scripts/$2.py" "$1" "${@:4}" 2>&1 | tee "$out/$1-$3.txt"
)
failed=0
attempt() {
  echo "Starting $*"
  measure "$@" || { echo "Failed $*"; failed=1; }
}
attempt stash bench probe probe
bash scripts/build-minio.sh >"$out/build-minio.log" 2>&1
go version -m target/minio >"$out/minio-version.txt"
attempt minio bench probe probe
for engine in stash minio; do
  for workload in small smallput mixed get put put1; do
    attempt "$engine" bench "$workload" "$workload"
  done
done
attempt plain bench small small
STASH_OVERRIDE=deploy/profile.yml attempt stash profile profile
for workload in refusal overhead catchup; do
  attempt stash disk-bench "$workload" "$workload"
done
exit "$failed"

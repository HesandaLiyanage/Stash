#!/usr/bin/env bash
set -euo pipefail
export AWS_DEFAULT_REGION=us-east-1 AWS_ENDPOINT_URL=http://localhost:9000 AWS_MAX_ATTEMPTS=1
build=--build
if [[ ${STASH_PREBUILT:-0} == 1 ]]; then build=--no-build; fi
docker compose -f deploy/docker-compose.yml up "$build" -d
for i in {1..60}; do curl -fsS "$AWS_ENDPOINT_URL/health" && break || sleep 1; done
dir=$(mktemp -d)
bucket=stash-smoke-$(date +%s)
aws s3 mb s3://"$bucket"
head -c 3000000 /dev/urandom > "$dir/in"
aws s3 cp "$dir/in" s3://"$bucket"/cat --no-progress
aws s3 cp s3://"$bucket"/cat "$dir/out" --no-progress
shasum -a 256 "$dir/in" "$dir/out"
cmp "$dir/in" "$dir/out"
aws s3 rm s3://"$bucket"/cat
aws s3 rb s3://"$bucket"
rm "$dir/in" "$dir/out"
rmdir "$dir"

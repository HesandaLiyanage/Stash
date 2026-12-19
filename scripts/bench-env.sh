#!/usr/bin/env bash
# Source with the engine name. Use a unique Compose project per benchmark engine.
export WARP_ACCESS_KEY="$AWS_ACCESS_KEY_ID" WARP_SECRET_KEY="$AWS_SECRET_ACCESS_KEY"
export AWS_DEFAULT_REGION=us-east-1 AWS_ENDPOINT_URL=http://localhost:9000 AWS_MAX_ATTEMPTS=1
export COMPOSE_PROJECT_NAME="measure$1"
case "$1" in
  stash) export COMPOSE_FILE=deploy/docker-compose.yml${STASH_OVERRIDE:+:$STASH_OVERRIDE} ;;
  minio)
    export COMPOSE_FILE=deploy/minio.yml
    # MinIO requires a Host header even for the health endpoint.
    sed 's|option httpchk GET /health|option httpchk\
    http-check send meth GET uri /minio/health/live ver HTTP/1.1 hdr Host localhost|' deploy/haproxy.cfg >target/minio.cfg
    ;;
  plain)
    export COMPOSE_FILE=deploy/baseline.yml
    mkdir -p target/plain
    git archive f7c3142 | tar -x -C target/plain
    # Warp checks bucket existence before timing. The baseline lacks HeadBucket.
    sed -e '/^    server [b-f] /d' -e '/^    default_backend/i\
    http-request return status 200 if { method HEAD } { path /bench-plain /bench-plain/ }
' deploy/haproxy.cfg >target/plain.cfg
    ;;
  *) exit 2 ;;
esac

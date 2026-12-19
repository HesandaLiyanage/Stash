#!/usr/bin/env bash
set -euo pipefail
# RELEASE.2025-09-07T16-13-09Z, from the annotated tag.
sha=07c3a429bfed433e49018cb0f78a52145d4bedeb
mkdir -p target/minio-build
cd target/minio-build
curl -fsSL "https://codeload.github.com/minio/minio/tar.gz/$sha" -o source.tar.gz
tar -xzf source.tar.gz --strip-components 1
grep 'EC:2' docs/erasure/storage-class/README.md | head
GOMODCACHE="$PWD/modules" GOCACHE="$PWD/cache" GOOS=linux GOARCH="$(go env GOARCH)" CGO_ENABLED=0 go build -p 2 -trimpath -ldflags="-s -w" -o ../minio .

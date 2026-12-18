#!/usr/bin/env bash
set -eu
date -u
git rev-parse HEAD
git status --porcelain --untracked-files=no
uname -a
if [[ $(uname) = Darwin ]]; then
  sysctl machdep.cpu.brand_string hw.ncpu hw.memsize
  diskutil info / | grep -E 'Solid State|Protocol|Disk Size'
  sw_vers
else
  lscpu
  free -b
  lsblk -o NAME,SIZE,ROTA,TYPE
fi
docker version
docker info --format 'Docker CPUs {{.NCPU}} RAM {{.MemTotal}}'
docker compose version
docker compose -f deploy/docker-compose.yml exec -T stash-a java -version
aws --version

<p align="center">
  <img src="docs/logo.svg" alt="Stash logo" width="84" height="84" />
</p>

<h1 align="center">Stash</h1>

<p align="center">
  <strong>S3-compatible distributed object store in Java 25</strong><br/>
  Reed–Solomon (4+2) erasure coding · Quorum writes (5/6) &amp; reads (4/6) · Per-block CRC32C bit-rot detection &amp; self-healing
</p>

<p align="center">
  <a href="results/compat.md">AWS CLI &amp; SDK v2 Verified</a> ·
  <a href="results/chaos.md">30,000-Key Chaos Proof (0 Loss)</a> ·
  <a href="results/bench.md">Linux NVMe Benchmarks vs MinIO</a> ·
  <a href="docs/hld.md">Architecture &amp; Failure Model</a>
</p>

---

Stash stores every object across **6 independent nodes** using **Reed–Solomon (4+2)** erasure coding over 1 MiB blocks (4 data shards + 2 parity shards). Any 4 shards reconstruct the block, so the cluster survives **losing any 2 nodes with zero data loss** at **1.5×** storage overhead instead of 3× replication. Every piece carries a big-endian **CRC32C** checksum so silent disk corruption (bit rot) is caught before reaching a client, rebuilt on the fly, and repaired automatically.

## Key results (measured, raw logs committed)

- **Zero data loss under chaos ([`results/chaos.md`](results/chaos.md)):** 30,000 acknowledged keys across 3 seeded fault runs (`SIGKILL` up to 2 nodes at once, `docker pause`, ENOSPC, 1% shard bit rot) → **0 lost**, **0 corrupted reads**, **0 resurrected deletes**, **1,794 flipped shards restored**.
- **Throughput vs MinIO `EC:2` ([`results/bench.md`](results/bench.md)):** **759.2 MiB/s GET (63.2% of MinIO)** and **91.8 MiB/s PUT (52.9% of MinIO)** on 64 MiB objects on identical Linux NVMe hardware (`warp v1.8.2`, medians of 3 trials).
- **Degraded resilience:** Reads continue at **92.5%** throughput with 1 node down and **90.2% (685.0 MiB/s, 0 errors)** with **2 of 6 nodes down**; writes cleanly refuse with **HTTP 503** before reading the body when quorum (5/6) is unavailable.
- **Fast recovery & storage efficiency:** Full **10 GB** wiped-node rebuild in **81.7 s (122.4 MB/s)** with 160/160 SHA-256 verified shards; **1.501×** on-disk footprint for 64 MiB objects.

## Architecture

```text
       AWS CLI v2  ·  AWS SDK for Java v2  ·  MinIO Warp
                          │ S3 over HTTP (SigV4)
                   HAProxy :9000  (leastconn, /health, denies /internal/)
                          │
              any Jetty 12 node coordinates (Java 25 virtual threads)
               ┌────┬────┬┴───┬────┬────┐
               a    b    c    d    e    f
               D0   D1   D2   D3   P0   P1   ← placement rotates per hash(bucket/key)
               │    │    │    │    │    │
             six independent Docker volumes  (tmp → fsync → atomic meta rename)
```

- **No central metadata database:** each node stores a `meta` label next to its shard file. The newest version ID (`<millis>-<uuid>`) held by ≥ 4 nodes wins; deletes write tombstone versions so returning nodes cannot resurrect deleted keys.
- **Two-phase quorum writes (`W = 5`, `R = 4`):** prepare streams shards in parallel and fsyncs on each node; commit atomically switches labels only after ≥ 5 prepares succeed; failures abort and clean up everywhere.
- **Self-healing:** degraded reads queue damaged/missing shards for immediate background rewrite, while a rate-limited scanner catches up restarted nodes and scrubs on-disk CRCs.

## Run in 1 minute

Requires Docker Compose, OpenSSL, and AWS CLI v2. Keep the shell open for the demo credentials:

```sh
export AWS_ACCESS_KEY_ID=$(openssl rand -hex 10)
export AWS_SECRET_ACCESS_KEY=$(openssl rand -hex 24)
export STASH_INTERNAL_SECRET=$(openssl rand -hex 32)
export AWS_DEFAULT_REGION=us-east-1 AWS_ENDPOINT_URL=http://localhost:9000
export COMPOSE_PROJECT_NAME=stashdemo COMPOSE_FILE=deploy/docker-compose.yml

bash scripts/smoke.sh
aws s3 mb s3://photos
aws s3 cp README.md s3://photos/example
aws s3 cp s3://photos/example - | cmp README.md -
aws s3 ls s3://photos/
```

The [smoke script](scripts/smoke.sh) starts all 6 nodes behind HAProxy, waits for health convergence, and verifies a random upload/download round trip. Inspect [HAProxy stats](http://localhost:8404/) or [node metrics](http://localhost:9000/metrics). Tear down with `docker compose down` (add `-v` to wipe demo volumes).

## Supported S3 subset

| Area | Operations |
|---|---|
| Buckets | `CreateBucket`, `HeadBucket`, `ListBuckets`, `DeleteBucket` |
| Objects | `PutObject`, `HeadObject`, `GetObject` (whole & single byte range), `DeleteObject`, `ListObjectsV2` |
| Multipart | `CreateMultipartUpload`, `UploadPart`, `ListParts`, `CompleteMultipartUpload`, `AbortMultipartUpload` |
| Auth & Integrity | AWS SigV4 (header, `UNSIGNED-PAYLOAD`, streaming chunks & trailers), `Content-MD5`, `x-amz-checksum-*`, `x-amz-meta-*` |

See the full test matrix in [`results/compat.md`](results/compat.md).

## Evaluation

### 1. Chaos & fault injection ([`results/chaos.md`](results/chaos.md))

Three post-fix seeded runs on Docker Desktop for macOS (Apple M2) injected `SIGKILL` (up to 2 nodes down), `docker pause`, ENOSPC, and 1% shard bit rot during concurrent writes, overwrites, deletes, and reads, then verified every live key by SHA-256 and every deleted key by `GET`. *(An earlier [failed run](results/raw/chaos-461.log) uncovered a stale-endpoint routing bug that was fixed and pinned with a regression test.)*

| Acknowledged keys | Live hashes verified | Deletes verified | Lost | Corrupted reads | Resurrected deletes | Flipped shards restored |
|---:|---:|---:|---:|---:|---:|---:|
| 30,000 | 29,781 | 219 | **0** | **0** | **0** | 1,794 |

### 2. Performance vs MinIO `EC:2` ([`results/bench.md`](results/bench.md))

Same-host comparison on Linux NVMe (Intel Xeon Platinum 8573C, 4 vCPUs, 15.6 GiB RAM, 6 nodes + HAProxy, 4+2 erasure coding for both Stash and MinIO `EC:2`, medians of 3 trials in `warp v1.8.2` at `31692eb`):

| Benchmark | Stash (median) | MinIO `EC:2` (median) | Comparison |
|---|---:|---:|---|
| 64 MiB PUT (6/6, c=16) | **91.79 MiB/s** | 173.56 MiB/s | **52.9% of MinIO** |
| 64 MiB GET (6/6, c=16) | **759.18 MiB/s** | 1,201.38 MiB/s | **63.2% of MinIO** |
| 64 MiB GET (1 node down) | **702.29 MiB/s** | 1,195.94 MiB/s | **92.5% of healthy**, 0 errors |
| 64 MiB GET (2 nodes down) | **685.04 MiB/s** | 1,229.28 MiB/s | **90.2% of healthy**, 0 errors |
| 64 MiB PUT (1 node down) | **127.48 MiB/s** | 149.69 MiB/s | **138.9% of healthy** / 85.2% of MinIO |
| 64 MiB PUT (2 nodes down) | **3/3 HTTP 503** | — | Refused before body, 0 leftovers |
| 4 KiB GET (c=32) | **700.5 obj/s** (p99 111.5 ms) | 1,398.0 obj/s (p99 52.0 ms) | **50.1% of MinIO** (single-node `f7c3142`: 5,715.9 obj/s, p99 26.2 ms) |
| 4 KiB PUT (c=32) | **73.7 obj/s** (p99 1,017.9 ms) | 385.3 obj/s (p99 358.6 ms) | Per-node shard + label fsyncs vs MinIO inlining |
| 1 MiB Mixed (c=20) | **81.18 MiB/s** (134.9 obj/s) | 267.76 MiB/s (446.5 obj/s) | **30.3% of MinIO** |
| Storage overhead (`du`) | **1.501×** (64 MiB) / 18.28× (4 KiB) | — | vs 3× for 3-way replication |
| JMH codec (1 core, 1 MiB) | **1.32 GB/s** encode · **1.29 GB/s** decode-2 | — | CRC32C: **69.21 GB/s** (`InputOutputByteTableCodingLoop`) |

### 3. Wiped-node recovery (`10 GB`, Linux)

Three independent 10 GB node rebuilds at `3161292` (Intel Xeon Platinum 8370C, [raw journal](results/raw/linux-50434952131/rebuild.log)) wiped one node's volume, restarted it, and verified the SHA-256 inventory of all 160 rebuilt shard files against the original:

| 10 GB wiped-node rebuild | Minimum | Median | Maximum |
|---|---:|---:|---:|
| Time including full SHA-256 verification | 78.0 s | **81.7 s** | 83.5 s |
| Object throughput restored | 119.7 MB/s | **122.4 MB/s** | 128.2 MB/s |

## Known limitations

- **Not linearizable on concurrent same-key writes:** two coordinators writing the same key concurrently resolve by highest version ID (last-version-wins); there is no distributed namespace lock.
- **2 nodes down blocks writes:** write quorum `W = 5` guarantees overlap with read quorum `R = 4`, so writes return `503 SlowDown` when 2 nodes are down. If 1 node missed a write, full 2-node-loss tolerance for that object requires catch-up to finish first.
- **Single HAProxy & single-host Compose:** HAProxy is a single point of failure in the demo topology, and TLS is expected to terminate at an upstream reverse proxy.
- **Small-object amplification:** each object creates a directory, shard file, and `meta` file per node (18.28× footprint for 4 KiB objects); small-object segment packing is planned future work.
- **Out of scope:** S3 versioning API, IAM/bucket policies, encryption, lifecycle rules, presigned URLs, dynamic cluster membership/rebalancing, cross-region replication.

## Reproduce everything

```bash
# Unit + in-JVM cluster tests (161 tests) + 4 core correctness mutation checks
mvn -B -ntp verify
python3 scripts/mutations.py

# AWS CLI v2 + AWS SDK for Java v2 compatibility suite (against running cluster)
bash scripts/compat.sh
mvn -B -ntp -f verification/pom.xml test

# Full Linux NVMe benchmark suite vs MinIO (also runs in .github/workflows/measure.yml)
bash scripts/measure-linux.sh

# 3 × 10,000-key chaos runs (disposable Docker host)
RUN_LABEL=-bound bash scripts/chaos.sh 461 523 601
python3 scripts/chaos-report.py

# 10 GB wiped-node rebuild (also runs in .github/workflows/rebuild.yml)
export STASH_OVERRIDE=deploy/rebuild.yml
source scripts/bench-env.sh stash
mkdir -p target && python3 -u scripts/disk-bench.py stash heal
```

## Documentation

[How Stash works](docs/how-stash-works.md) · [High-level design & failure model](docs/hld.md) · [Interview deep-dive notes](docs/interview.md) · [Compatibility matrix](results/compat.md) · [Chaos report](results/chaos.md) · [Benchmarks](results/bench.md) · [CV bullets](results/cv-bullets.md)

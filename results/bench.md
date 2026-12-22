# Performance benchmarks on Linux NVMe

All 12 benchmarks from the build specification ran on GitHub Actions Linux (`ubuntu-latest`) with 3 independent trials per workload. Medians are reported with `(min–max)`. Every raw log, warp `.json.zst`, JMH JSON, JFR summary and `docker stats` snapshot is committed unmodified under [`results/raw/linux-50860166904/`](raw/linux-50860166904/) (and [`results/raw/linux-50434952131/`](raw/linux-50434952131/) for the 10 GB wiped-node rebuild).

## Environment

| Property | Same-host comparison (`#1–#8, #10–#12`) | 10 GB wiped-node rebuild (`#9`) |
|---|---|---|
| Date (UTC) | 2026-12-21 | 2026-12-19 |
| Git commit | `98c75c3007177fe899cb2677fbb2e840d15680cc` | `3161292` (workflow run `50434952131`) |
| CPU | AMD EPYC 9V45 (4 vCPUs: 2 cores × 2 threads) | Intel Xeon Platinum 8370C (4 vCPUs) |
| RAM | 15.6 GiB (16,759,398,400 B) | 15.6 GiB |
| Disk | 150 GB NVMe (`nvme0n1`, `ROTA=0`) | Linux runner SSD/NVMe |
| OS / Kernel | Ubuntu Linux `7.0.0-1024-azure` (`x86_64`) | Ubuntu Linux (`x86_64`) |
| Docker | Docker Engine 29.4.2, Compose v5.1.3 | Docker Engine on `ubuntu-latest` |
| Java | Eclipse Temurin OpenJDK 25.0.5.1 LTS (`-Xmx256m -XX:ActiveProcessorCount=2 -Dstash.codingLoop=7`) | Eclipse Temurin OpenJDK 25 |
| MinIO | `RELEASE.2025-09-07T16-13-09Z` (commit `07c3a429`), 6 nodes, `MINIO_STORAGE_CLASS_STANDARD=EC:2`, `GOMAXPROCS=2` | — |
| Benchmark client | MinIO `warp v1.8.2` (`--lookup path --disable-multipart`) | `scripts/disk-bench.py stash heal` |
| Load balancer | HAProxy `3.2-alpine` (`leastconn`, `:9000`) for Stash, MinIO and single-node `f7c3142` | HAProxy `3.2-alpine` |

**Same-host note:** All 6 storage containers, HAProxy, and `warp` share one 4-vCPU VM and one NVMe volume. Both Stash and MinIO run with 6 nodes, 4+2 erasure coding (`EC:2`), identical HAProxy `leastconn` routing, and 2-CPU limits per container.

**Client signing & multipart notes:** `warp` sends SigV4 requests over plain HTTP (`--host 127.0.0.1:9000 --lookup path`) with `--disable-multipart` so 64 MiB PUTs exercise single-part streaming end to end. Multipart 100 MiB uploads are verified separately in [`results/compat.md`](compat.md).

---

## Summary of all 12 benchmarks

| # | Benchmark | Stash median (min–max) | MinIO median (min–max) | Comparison / Target | Status |
|---:|---|---|---|---|---|
| 1 | Large PUT (`64 MiB`, c=16, 2m) | **93.00 MiB/s** (92.62–109.29) | 177.53 MiB/s (174.60–178.99) | **52.4% of MinIO** (target ≥ 50%) | **Met** |
| 2 | Large GET (`64 MiB`, c=16, 2m) | **964.95 MiB/s** (823.60–986.72) | 1,620.13 MiB/s (1,619.15–1,651.69) | **59.6% of MinIO** (target ≥ 60%) | Missed by 0.4% |
| 3a | Small GET (`4 KiB`, c=32, 30s) | **627.3 obj/s** (411.1–1,082.1), p50 **45.5 ms**, p99 **122.4 ms** | 1,979.5 obj/s (1,965.4–1,994.6), p50 16.0 ms, p99 40.3 ms | 31.7% of MinIO (target p99 < 50 ms) | Missed |
| 3b | Small PUT (`4 KiB`, c=32, 30s) | **81.5 obj/s** (78.0–84.1), p50 **383.8 ms**, p99 **882.9 ms** | 476.9 obj/s (474.8–486.0), p50 14.0 ms, p99 352.0 ms | 17.1% of MinIO (target p99 < 100 ms) | Missed (expected; see notes) |
| 4 | Mixed (`1 MiB`, c=20, 30s) | **81.08 MiB/s**, **135.8 obj/s** (GET 60.9, PUT 20.1 MiB/s) | 306.68 MiB/s, 511.2 obj/s (GET 230.0, PUT 76.7 MiB/s) | 26.4% of MinIO (no target) | Reported |
| 5 | Degraded GET, 1 node down (`64 MiB`, c=16, 2m) | **861.46 MiB/s** (856.05–864.50), **0 errors** | 1,661.16 MiB/s (1,656.03–1,685.01) | **89.3% of healthy GET** (target ≥ 80%) | **Met** |
| 6 | Degraded GET, 2 nodes down (`64 MiB`, c=16, 2m) | **865.89 MiB/s** (837.50–868.90), **0 errors** | 1,753.43 MiB/s (1,703.50–1,759.50) | **89.7% of healthy GET, 0 errors** (target ≥ 50%, 0 errors) | **Met** |
| 7 | Degraded PUT, 1 node down (`64 MiB`, c=16, 2m) | **137.67 MiB/s** (132.87–138.01), **0 errors** | 151.59 MiB/s (151.29–152.09) | **148.0% of healthy PUT** / **90.8% of MinIO** (target ≥ 70% healthy) | **Met** |
| 8 | Write, 2 nodes down (`1 MiB`, `Expect: 100-continue`) | **3/3 `HTTP 503`** before body sent; **0/36** shards/labels left | — | Clean 503 refusal, zero leftovers | **Met** |
| 9 | Heal rate (`10 GB` wiped node, 3 trials) | **81.7 s** (78.0–83.5 s), **122.4 MB/s** (119.7–128.2 MB/s), 160/160 SHA-256 verified | — | Target < 5 min (300 s) | **Met** |
| 10 | Storage overhead (`du` across 6 volumes ÷ payload) | **1.501×** for 64 MiB objects (8 × 64 MiB); **18.28×** for 4 KiB objects (64 × 4 KiB) | — | Target ≈ 1.5× for 64 MiB (vs 3× replication) | **Met** |
| 11 | Erasure codec + CRC32C (JMH, 1 core, 1 MiB block) | Encode **1.42 GB/s**, Decode-1 **2.82 GB/s**, Decode-2 **1.46 GB/s**, CRC32C **62.81 GB/s** | — | Single-core encode is **14.6×** cluster PUT (target ≥ 3×) | **Met** |
| 12 | Latency overhead vs single node (`f7c3142`, `4 KiB` GET, c=32) | Cluster: p50 **45.5 ms**, p99 **122.4 ms** (627.3 obj/s) vs Single-node: p50 **3.8 ms**, p99 **22.5 ms** (8,189.6 obj/s) | — | Overhead: **+41.7 ms p50**, **+99.9 ms p99** | Reported |

**Additional catch-up measurement (from [`stash-catchup.txt`](raw/linux-50860166904/stash-catchup.txt)):** Stopping node `f` for 60 s while uploading 100 × 4 KiB objects, then restarting it: all 100 labels restored in median **7.77 s** (7.73–7.80 s) across 3 trials.

---

## Detailed latency and per-operation breakdown

### Warp throughput and request latency (medians across 3 trials)

| Workload | Engine | Throughput (MiB/s) | Ops/s | p50 | p99 | Errors | Raw logs |
|---|---|---:|---:|---:|---:|---:|---|
| 64 MiB PUT (6/6) | Stash | 93.00 (92.62–109.29) | 1.45 | 10,324.4 ms | 16,006.7 ms | 0 | [`stash-put-{1..3}.log`](raw/linux-50860166904/stash-put-1.log) |
| 64 MiB PUT (6/6) | MinIO | 177.53 (174.60–178.99) | 2.77 | 5,806.8 ms | 6,068.0 ms | 0 | [`minio-put-{1..3}.log`](raw/linux-50860166904/minio-put-1.log) |
| 64 MiB PUT (1 down) | Stash | 137.67 (132.87–138.01) | 2.15 | 7,501.6 ms | 10,530.2 ms | 0 | [`stash-put1-{1..3}.log`](raw/linux-50860166904/stash-put1-1.log) |
| 64 MiB PUT (1 down) | MinIO | 151.59 (151.29–152.09) | 2.37 | 7,093.5 ms | 7,227.7 ms | 0 | [`minio-put1-{1..3}.log`](raw/linux-50860166904/minio-put1-1.log) |
| 64 MiB GET (6/6) | Stash | 964.95 (823.60–986.72) | 15.08 | 1,049.2 ms | 1,657.7 ms | 0 | [`stash-read0-{1..3}.log`](raw/linux-50860166904/stash-read0-1.log) |
| 64 MiB GET (6/6) | MinIO | 1,620.13 (1,619.15–1,651.69) | 25.31 | 610.4 ms | 988.7 ms | 0 | [`minio-read0-{1..3}.log`](raw/linux-50860166904/minio-read0-1.log) |
| 64 MiB GET (1 down) | Stash | 861.46 (856.05–864.50) | 13.46 | 1,179.0 ms | 1,856.0 ms | 0 | [`stash-read1-{1..3}.log`](raw/linux-50860166904/stash-read1-1.log) |
| 64 MiB GET (1 down) | MinIO | 1,661.16 (1,656.03–1,685.01) | 25.96 | 600.4 ms | 941.9 ms | 0 | [`minio-read1-{1..3}.log`](raw/linux-50860166904/minio-read1-1.log) |
| 64 MiB GET (2 down) | Stash | 865.89 (837.50–868.90) | 13.53 | 1,181.9 ms | 1,573.9 ms | 0 | [`stash-read2-{1..3}.log`](raw/linux-50860166904/stash-read2-1.log) |
| 64 MiB GET (2 down) | MinIO | 1,753.43 (1,703.50–1,759.50) | 27.40 | 569.3 ms | 858.9 ms | 0 | [`minio-read2-{1..3}.log`](raw/linux-50860166904/minio-read2-1.log) |
| 4 KiB GET (c=32) | Stash | 2.45 (1.61–4.23) | 627.30 | 45.5 ms | 122.4 ms | 0 | [`stash-smallget-{1..3}.log`](raw/linux-50860166904/stash-smallget-1.log) |
| 4 KiB GET (c=32) | MinIO | 7.73 (7.68–7.79) | 1,979.47 | 16.0 ms | 40.3 ms | 0 | [`minio-smallget-{1..3}.log`](raw/linux-50860166904/minio-smallget-1.log) |
| 4 KiB GET (c=32) | Plain (`f7c3142`) | 31.99 (31.29–32.37) | 8,189.56 | 3.8 ms | 22.5 ms | 0 | [`plain-smallget-{1..3}.log`](raw/linux-50860166904/plain-smallget-1.log) |
| 4 KiB PUT (c=32) | Stash | 0.32 (0.30–0.33) | 81.49 | 383.8 ms | 882.9 ms | 0 | [`stash-smallput-{1..3}.log`](raw/linux-50860166904/stash-smallput-1.log) |
| 4 KiB PUT (c=32) | MinIO | 1.86 (1.85–1.90) | 476.92 | 14.0 ms | 352.0 ms | 0 | [`minio-smallput-{1..3}.log`](raw/linux-50860166904/minio-smallput-1.log) |
| Mixed 1 MiB (c=20) | Stash | 81.08 (73.17–82.21) | 135.75 | GET 173.9 / PUT 232.1 ms | GET 419.5 / PUT 409.1 ms | 0 | [`stash-mixed-{1..3}.log`](raw/linux-50860166904/stash-mixed-1.log) |
| Mixed 1 MiB (c=20) | MinIO | 306.68 (292.62–326.03) | 511.15 | GET 27.4 / PUT 97.0 ms | GET 54.4 / PUT 187.4 ms | 0 | [`minio-mixed-{1..3}.log`](raw/linux-50860166904/minio-mixed-1.log) |

### JMH coding-loop selection and codec micro-benchmark (#11)

All 12 Backblaze `CodingLoop.ALL_CODING_LOOPS` implementations were benchmarked with JMH (`3` runs each, 1 thread, 1 MiB block). Index `7` (`InputOutputByteTableCodingLoop`) achieved the highest median parity throughput (**1.54 GB/s**, vs 0.16–0.59 GB/s for the other 11 loops) and passed the pinned-parity SHA-256 test ([`parity.log`](raw/linux-50860166904/parity.log)).

| Operation (1 MiB block, 1 core) | Median (GB/s) | Min (GB/s) | Max (GB/s) | Median (ops/s) |
|---|---:|---:|---:|---:|
| `encode` (4+2) | **1.42** | 1.38 | 1.44 | 1,357.3 |
| `decodeOne` (1 shard lost) | **2.82** | 2.80 | 2.84 | 2,691.2 |
| `decodeTwo` (2 shards lost) | **1.46** | 1.44 | 1.48 | 1,387.6 |
| `crc32c` (1 MiB buffer) | **62.81** | 61.04 | 63.93 | 59,900.1 |

Raw JMH files: [`jmh.log`](raw/linux-50860166904/jmh.log), [`jmh-1..3.json`](raw/linux-50860166904/jmh-1.json), [`loops-1..3.json`](raw/linux-50860166904/loops-1.json).

### Container resource snapshots (`docker stats`, trial 2)

| Workload | HAProxy CPU / RAM | Storage node CPU range | Storage node RAM range |
|---|---|---|---|
| Stash 64 MiB PUT (6/6) | 3.5% / 48.1 MiB | 8.6%–30.4% | 276–295 MiB |
| MinIO 64 MiB PUT (6/6) | 0.1% / 12.3 MiB | 1.4%–8.3% | 151–181 MiB |
| Stash 64 MiB GET (6/6) | 72.0% / 101.4 MiB | 37.4%–63.7% | 232–270 MiB |
| MinIO 64 MiB GET (6/6) | 134.9% / 260.1 MiB | 21.6%–31.2% | 246–324 MiB |
| Stash 64 MiB GET (2 down) | 69.6% / 26.2 MiB | 59.5%–66.0% | 288–371 MiB |
| Stash 4 KiB GET (c=32) | 9.2% / 12.8 MiB | 55.1%–63.4% | 366–370 MiB |
| MinIO 4 KiB GET (c=32) | 26.4% / 14.5 MiB | 47.6%–52.4% | 288–299 MiB |
| Plain `f7c3142` 4 KiB GET | 51.6% / 13.3 MiB | 109.8% (1 node) | 261 MiB |

---

## Bottleneck analysis (JFR + `docker stats`)

1. **Large PUT (93.0 MiB/s vs MinIO 177.5 MiB/s) is disk-fsync bound, not CPU or codec bound:** All 6 Stash nodes used only 9–30% CPU during 64 MiB PUTs, and single-core RS encoding runs at 1,423 MB/s (14.6× cluster PUT). Stopping 1 node (`put1`) increased Stash PUT throughput by 48% (to **137.7 MiB/s**, **90.8% of MinIO**) because writing 5 shards instead of 6 reduced fsync contention on the shared NVMe drive.
2. **Large GET (965.0 MiB/s vs MinIO 1,620.1 MiB/s) is bound by internal HTTP/stream overhead:** A 30-second JFR profile during 64 MiB GET ([`stash-profile.txt`](raw/linux-50860166904/stash-profile.txt), 272 JVM CPU samples / 185 with Stash frames) shows the top frames are `ProgressStream` (46 samples — per-read idle-timeout tracking), `HttpClientImpl$SelectorManager` (29 samples), `RemoteShardStore.call` (20 samples), and `Coordinator.internal` (19 samples), ahead of `ErasureCodec.decode` (12 samples).
3. **Small-object PUT (81.5 obj/s, p99 882.9 ms) and storage overhead (18.28× for 4 KiB):** Each Stash PUT performs a 6-way label check, creates a temporary shard file + fsync + directory fsync, writes a temporary `meta` file + atomic rename + directory fsync, and settles on each node. MinIO inlines small objects into its metadata file. Packing small objects into append-only segments (future work) would address both latency and filesystem block overhead.

---

## Reproduce

The GitHub Actions workflow [`.github/workflows/measure.yml`](../.github/workflows/measure.yml) runs `scripts/measure-linux.sh` end to end on a dedicated Linux Docker host:

```bash
export AWS_ACCESS_KEY_ID=$(openssl rand -hex 10)
export AWS_SECRET_ACCESS_KEY=$(openssl rand -hex 24)
export STASH_INTERNAL_SECRET=$(openssl rand -hex 32)
bash scripts/measure-linux.sh
```

Exact `warp` commands invoked by [`scripts/bench.py`](../scripts/bench.py) (3 trials each):

```bash
# Large PUT (6/6 and 1-node-down)
target/warp put --host 127.0.0.1:9000 --region us-east-1 --lookup path \
  --bucket bench-stash --obj.size 64MiB --concurrent 16 --duration 2m --disable-multipart --no-color --noclear

# Large GET (6/6, 1-node-down, 2-nodes-down)
target/warp get --host 127.0.0.1:9000 --region us-east-1 --lookup path \
  --bucket bench-stash --obj.size 64MiB --concurrent 16 --duration 2m --disable-multipart --no-color --noclear \
  --list-existing --objects 16

# Small GET / PUT (4 KiB, c=32)
target/warp get --host 127.0.0.1:9000 --region us-east-1 --lookup path \
  --bucket bench-stash --obj.size 4KiB --concurrent 32 --duration 30s --disable-multipart --no-color --noclear \
  --list-existing --objects 64
target/warp put --host 127.0.0.1:9000 --region us-east-1 --lookup path \
  --bucket bench-stash --obj.size 4KiB --concurrent 32 --duration 30s --disable-multipart --no-color --noclear

# Mixed workload (1 MiB, c=20)
target/warp mixed --host 127.0.0.1:9000 --region us-east-1 --lookup path \
  --bucket bench-stash --obj.size 1MiB --concurrent 20 --duration 30s --disable-multipart --no-color --noclear \
  --objects 200
```

The 10 GB wiped-node rebuild (#9) runs via [`.github/workflows/rebuild.yml`](../.github/workflows/rebuild.yml):

```bash
export STASH_OVERRIDE=deploy/rebuild.yml
source scripts/bench-env.sh stash
mkdir -p target
python3 -u scripts/disk-bench.py stash heal
```

# Performance benchmarks on Linux NVMe

All 12 benchmarks from the build specification ran on GitHub Actions Linux (`ubuntu-latest`) with 3 independent trials per workload. Medians are reported with `(min–max)`. Every raw log, warp `.json.zst`, JMH JSON, JFR summary and `docker stats` snapshot is committed unmodified under [`results/raw/linux-50983740335/`](raw/linux-50983740335/) (latest optimized run at `31692eb`), [`results/raw/linux-50860166904/`](raw/linux-50860166904/) (pre-optimization baseline at `98c75c3`), and [`results/raw/linux-50434952131/`](raw/linux-50434952131/) (10 GB wiped-node rebuild).

## Environment (latest run `50983740335`)

| Property | Same-host comparison (`#1–#8, #10–#12`) | 10 GB wiped-node rebuild (`#9`) |
|---|---|---|
| Date (UTC) | 2026-12-22 | 2026-12-19 |
| Git commit | `31692eb5fe1702fc24bde75d4655fef35e8cc779` | `3161292` (workflow run `50434952131`) |
| CPU | Intel Xeon Platinum 8573C (4 vCPUs) | Intel Xeon Platinum 8370C (4 vCPUs) |
| RAM | 15.6 GiB (16,758,362,112 B) | 15.6 GiB |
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
| 1 | Large PUT (`64 MiB`, c=16, 2m) | **91.79 MiB/s** (71.51–94.84) | 173.56 MiB/s (170.92–174.08) | **52.9% of MinIO** (target ≥ 50%) | **Met** |
| 2 | Large GET (`64 MiB`, c=16, 2m) | **759.18 MiB/s** (680.01–778.97) | 1,201.38 MiB/s (1,199.58–1,212.27) | **63.2% of MinIO** (target ≥ 60%) | **Met** |
| 3a | Small GET (`4 KiB`, c=32, 30s) | **700.5 obj/s** (441.3–946.2), p50 **42.0 ms**, p99 **111.5 ms** | 1,398.0 obj/s (1,365.9–1,404.7), p50 24.0 ms, p99 **52.0 ms** | **50.1% of MinIO** (target p99 < 50 ms; MinIO also 52.0 ms on this shared 4-vCPU VM) | Missed |
| 3b | Small PUT (`4 KiB`, c=32, 30s) | **73.7 obj/s** (72.4–76.8), p50 **401.4 ms**, p99 **1,017.9 ms** | 385.3 obj/s (372.6–385.4), p50 25.5 ms, p99 **358.6 ms** | **19.1% of MinIO** (target p99 < 100 ms; shared single NVMe + per-node fsyncs vs MinIO inlining) | Missed (expected) |
| 4 | Mixed (`1 MiB`, c=20, 30s) | **81.18 MiB/s**, **134.9 obj/s** (GET 60.7, PUT 20.4 MiB/s) | 267.76 MiB/s, 446.5 obj/s (GET 201.0, PUT 66.7 MiB/s) | **30.3% of MinIO** (no target) | Reported |
| 5 | Degraded GET, 1 node down (`64 MiB`, c=16, 2m) | **702.29 MiB/s** (683.88–712.22), **0 errors** | 1,195.94 MiB/s (1,193.73–1,206.75) | **92.5% of healthy GET** (target ≥ 80%) | **Met** |
| 6 | Degraded GET, 2 nodes down (`64 MiB`, c=16, 2m) | **685.04 MiB/s** (682.50–686.24), **0 errors** | 1,229.28 MiB/s (1,227.54–1,249.41) | **90.2% of healthy GET, 0 errors** (target ≥ 50%, 0 errors) | **Met** |
| 7 | Degraded PUT, 1 node down (`64 MiB`, c=16, 2m) | **127.48 MiB/s** (124.63–129.70), **0 errors** | 149.69 MiB/s (149.22–149.72) | **138.9% of healthy PUT** / **85.2% of MinIO** (target ≥ 70% healthy) | **Met** |
| 8 | Write, 2 nodes down (`1 MiB`, `Expect: 100-continue`) | **3/3 `HTTP 503`** before body sent; **0/36** shards/labels left | — | Clean 503 refusal, zero leftovers | **Met** |
| 9 | Heal rate (`10 GB` wiped node, 3 trials) | **81.7 s** (78.0–83.5 s), **122.4 MB/s** (119.7–128.2 MB/s), 160/160 SHA-256 verified | — | Target < 5 min (300 s) | **Met** |
| 10 | Storage overhead (`du` across 6 volumes ÷ payload) | **1.501×** for 64 MiB objects (8 × 64 MiB); **18.28×** for 4 KiB objects (64 × 4 KiB) | — | Target ≈ 1.5× for 64 MiB (vs 3× replication) | **Met** |
| 11 | Erasure codec + CRC32C (JMH, 1 core, 1 MiB block) | Encode **1.32 GB/s**, Decode-1 **2.54 GB/s**, Decode-2 **1.29 GB/s**, CRC32C **69.21 GB/s** | — | Single-core encode is **13.7×** cluster PUT (target ≥ 3×) | **Met** |
| 12 | Latency overhead vs single node (`f7c3142`, `4 KiB` GET, c=32) | Cluster: p50 **42.0 ms**, p99 **111.5 ms** (700.5 obj/s) vs Single-node: p50 **5.8 ms**, p99 **26.2 ms** (5,715.9 obj/s) | — | Overhead: **+36.2 ms p50**, **+85.3 ms p99** | Reported |

**Additional catch-up measurement ([`stash-catchup.txt`](raw/linux-50983740335/stash-catchup.txt)):** Stopping node `f` for 60 s while uploading 100 × 4 KiB objects, then restarting it: all 100 labels restored in median **7.07 s** (6.64–7.21 s) across 3 trials.

---

## Optimization impact (`98c75c3` → `31692eb`)

Comparing relative performance against MinIO on the same machine before ([`linux-50860166904`](raw/linux-50860166904/), AMD EPYC 9V45) and after ([`linux-50983740335`](raw/linux-50983740335/), Intel Xeon Platinum 8573C) commit `e1b54cc` (reusing `ErasureCodec.STANDARD`, exact-size small-object buffers, removing `ProgressStream` virtual threads on non-streaming RPCs, parallel block shard reads, single-pass `peek`, and removing redundant `fsyncDir` calls):

| Metric | Before (`98c75c3`) | After (`31692eb`) | Change |
|---|---:|---:|---|
| 64 MiB GET (% of MinIO) | 59.6% | **63.2%** | **+3.6 pts** (crossed ≥ 60% target) |
| 64 MiB PUT (% of MinIO) | 52.4% | **52.9%** | +0.5 pts |
| 4 KiB GET (% of MinIO) | 31.7% | **50.1%** | **+58% relative speedup** |
| 4 KiB GET node RSS | 366–370 MiB | **232–246 MiB** | **−130 MiB/node** (less RAM than MinIO) |
| 4 KiB PUT (% of MinIO) | 17.1% | **19.1%** | +2.0 pts |
| 1 MiB Mixed (% of MinIO) | 26.4% | **30.3%** | +3.9 pts |
| 1-down / 2-down GET (% of healthy) | 89.3% / 89.7% | **92.5% / 90.2%** | +3.2 pts / +0.5 pts |
| 100-object catch-up time | 7.77 s | **7.07 s** | −9% |

---

## Detailed latency and per-operation breakdown (`50983740335`)

### Warp throughput and request latency (medians across 3 trials)

| Workload | Engine | Throughput (MiB/s) | Ops/s | p50 | p99 | Errors | Raw logs |
|---|---|---:|---:|---:|---:|---:|---|
| 64 MiB PUT (6/6) | Stash | 91.79 (71.51–94.84) | 1.43 | 10,896.9 ms | 16,319.3 ms | 0 | [`stash-put-{1..3}.log`](raw/linux-50983740335/stash-put-1.log) |
| 64 MiB PUT (6/6) | MinIO | 173.56 (170.92–174.08) | 2.71 | 5,910.9 ms | 7,452.4 ms | 0 | [`minio-put-{1..3}.log`](raw/linux-50983740335/minio-put-1.log) |
| 64 MiB PUT (1 down) | Stash | 127.48 (124.63–129.70) | 1.99 | 7,831.3 ms | 10,740.0 ms | 0 | [`stash-put1-{1..3}.log`](raw/linux-50983740335/stash-put1-1.log) |
| 64 MiB PUT (1 down) | MinIO | 149.69 (149.22–149.72) | 2.34 | 7,164.4 ms | 7,608.8 ms | 0 | [`minio-put1-{1..3}.log`](raw/linux-50983740335/minio-put1-1.log) |
| 64 MiB GET (6/6) | Stash | 759.18 (680.01–778.97) | 11.86 | 1,320.9 ms | 1,861.0 ms | 0 | [`stash-read0-{1..3}.log`](raw/linux-50983740335/stash-read0-1.log) |
| 64 MiB GET (6/6) | MinIO | 1,201.38 (1,199.58–1,212.27) | 18.77 | 836.0 ms | 1,195.0 ms | 0 | [`minio-read0-{1..3}.log`](raw/linux-50983740335/minio-read0-1.log) |
| 64 MiB GET (1 down) | Stash | 702.29 (683.88–712.22) | 10.97 | 1,450.7 ms | 2,013.7 ms | 0 | [`stash-read1-{1..3}.log`](raw/linux-50983740335/stash-read1-1.log) |
| 64 MiB GET (1 down) | MinIO | 1,195.94 (1,193.73–1,206.75) | 18.69 | 823.3 ms | 1,309.1 ms | 0 | [`minio-read1-{1..3}.log`](raw/linux-50983740335/minio-read1-1.log) |
| 64 MiB GET (2 down) | Stash | 685.04 (682.50–686.24) | 10.70 | 1,495.8 ms | 1,858.1 ms | 0 | [`stash-read2-{1..3}.log`](raw/linux-50983740335/stash-read2-1.log) |
| 64 MiB GET (2 down) | MinIO | 1,229.28 (1,227.54–1,249.41) | 19.21 | 799.8 ms | 1,168.5 ms | 0 | [`minio-read2-{1..3}.log`](raw/linux-50983740335/minio-read2-1.log) |
| 4 KiB GET (c=32) | Stash | 2.74 (1.72–3.70) | 700.47 | 42.0 ms | 111.5 ms | 0 | [`stash-smallget-{1..3}.log`](raw/linux-50983740335/stash-smallget-1.log) |
| 4 KiB GET (c=32) | MinIO | 5.46 (5.34–5.49) | 1,397.97 | 24.0 ms | 52.0 ms | 0 | [`minio-smallget-{1..3}.log`](raw/linux-50983740335/minio-smallget-1.log) |
| 4 KiB GET (c=32) | Plain (`f7c3142`) | 22.33 (20.60–22.62) | 5,715.93 | 5.8 ms | 26.2 ms | 0 | [`plain-smallget-{1..3}.log`](raw/linux-50983740335/plain-smallget-1.log) |
| 4 KiB PUT (c=32) | Stash | 0.29 (0.28–0.30) | 73.74 | 401.4 ms | 1,017.9 ms | 0 | [`stash-smallput-{1..3}.log`](raw/linux-50983740335/stash-smallput-1.log) |
| 4 KiB PUT (c=32) | MinIO | 1.50 (1.46–1.51) | 385.27 | 25.5 ms | 358.6 ms | 0 | [`minio-smallput-{1..3}.log`](raw/linux-50983740335/minio-smallput-1.log) |
| Mixed 1 MiB (c=20) | Stash | 81.18 (80.85–81.34) | 134.93 | GET 153.5 / PUT 249.5 ms | GET 346.7 / PUT 399.5 ms | 0 | [`stash-mixed-{1..3}.log`](raw/linux-50983740335/stash-mixed-1.log) |
| Mixed 1 MiB (c=20) | MinIO | 267.76 (265.97–269.34) | 446.51 | GET 27.1 / PUT 134.2 ms | GET 64.6 / PUT 238.6 ms | 0 | [`minio-mixed-{1..3}.log`](raw/linux-50983740335/minio-mixed-1.log) |

### JMH coding-loop selection and codec micro-benchmark (#11)

All 12 Backblaze `CodingLoop.ALL_CODING_LOOPS` implementations were benchmarked with JMH (`3` runs each, 1 thread, 1 MiB block). Index `7` (`InputOutputByteTableCodingLoop`) achieved the highest median parity throughput (**1.41 GB/s**, vs 0.15–0.86 GB/s for the other 11 loops) and passed the pinned-parity SHA-256 test ([`parity.log`](raw/linux-50983740335/parity.log)).

| Operation (1 MiB block, 1 core) | Median (GB/s) | Min (GB/s) | Max (GB/s) | Median (ops/s) |
|---|---:|---:|---:|---:|
| `encode` (4+2) | **1.32** | 1.31 | 1.34 | 1,259.9 |
| `decodeOne` (1 shard lost) | **2.54** | 2.39 | 2.54 | 2,418.1 |
| `decodeTwo` (2 shards lost) | **1.29** | 1.28 | 1.31 | 1,227.6 |
| `crc32c` (1 MiB buffer) | **69.21** | 69.15 | 69.37 | 66,001.2 |

Raw JMH files: [`jmh.log`](raw/linux-50983740335/jmh.log), [`jmh-1..3.json`](raw/linux-50983740335/jmh-1.json), [`loops-1..3.json`](raw/linux-50983740335/loops-1.json).

### Container resource snapshots (`docker stats`, trial 2)

| Workload | HAProxy CPU / RAM | Storage node CPU range | Storage node RAM range |
|---|---|---|---|
| Stash 64 MiB PUT (6/6) | 14.7% / 66.4 MiB | 41.0%–63.5% | 277–299 MiB |
| MinIO 64 MiB PUT (6/6) | 1.1% / 34.2 MiB | 2.2%–18.8% | 159–202 MiB |
| Stash 64 MiB GET (6/6) | 68.0% / 161.8 MiB | 33.8%–47.3% | 218–304 MiB |
| MinIO 64 MiB GET (6/6) | 112.6% / 118.6 MiB | 22.5%–30.3% | 263–282 MiB |
| Stash 64 MiB GET (2 down) | 56.0% / 13.1 MiB | 61.3%–76.8% | 320–379 MiB |
| Stash 4 KiB GET (c=32) | 14.7% / 13.1 MiB | 52.0%–66.5% | 232–246 MiB |
| MinIO 4 KiB GET (c=32) | 22.0% / 13.9 MiB | 49.4%–59.1% | 289–302 MiB |
| Plain `f7c3142` 4 KiB GET | 53.9% / 13.2 MiB | 128.8% (1 node) | 275 MiB |

---

## Bottleneck analysis (JFR + `docker stats`)

1. **Large PUT (91.8 MiB/s vs MinIO 173.6 MiB/s) is disk-fsync bound on the shared NVMe:** Single-core RS encoding runs at 1,321 MB/s (13.7× cluster PUT). Stopping 1 node (`put1`) increased Stash PUT throughput by 38.9% (to **127.5 MiB/s**, **85.2% of MinIO**) because writing 5 shards instead of 6 reduces concurrent fsync contention on the shared NVMe drive.
2. **Large GET (759.2 MiB/s = 63.2% of MinIO) is balanced across stream I/O, checksums and HTTP framing:** The JFR profile ([`stash-profile.txt`](raw/linux-50983740335/stash-profile.txt), 449 JVM CPU samples / 337 with Stash frames) shows top frames spread evenly across `Crc64Nvme.update` (36 samples — upload checksum during preload), `ProgressStream` (36), `ShardInput.readPiece` (33), `Coordinator.internal` (24), and `ErasureCodec.decode` (19).
3. **Small-object PUT (73.7 obj/s, p99 1,017.9 ms) and 4 KiB storage overhead (18.28×):** Each Stash PUT performs a 6-way label check, creates a shard file + `fsync`, writes a `meta` file + `fsync` + atomic rename + directory `fsync` across all 6 nodes (24 fsyncs per PUT on one shared NVMe), whereas MinIO inlines small objects into its metadata file (and still hits 358.6 ms p99 on this single-disk VM). Packing small objects into append-only segments (future work) would address both latency and filesystem block overhead.

---

## Reproduce

The GitHub Actions workflow [`.github/workflows/measure.yml`](../.github/workflows/measure.yml) runs `scripts/measure-linux.sh` end to end on a dedicated Linux Docker host:

```bash
export AWS_ACCESS_KEY_ID=$(openssl rand -hex 10)
export AWS_SECRET_ACCESS_KEY=$(openssl rand -hex 24)
export STASH_INTERNAL_SECRET=$(openssl rand -hex 32)
bash scripts/measure-linux.sh
```

The 10 GB wiped-node rebuild (#9) runs via [`.github/workflows/rebuild.yml`](../.github/workflows/rebuild.yml):

```bash
export STASH_OVERRIDE=deploy/rebuild.yml
source scripts/bench-env.sh stash
mkdir -p target
python3 -u scripts/disk-bench.py stash heal
```

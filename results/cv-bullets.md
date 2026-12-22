# Stash — CV bullets (measured numbers only)

Every number below comes directly from committed runs in [`results/compat.md`](compat.md), [`results/chaos.md`](chaos.md), and [`results/bench.md`](bench.md).

## Ready-to-use bullets

- Built **Stash**, an S3-compatible distributed object store in Java 25: Reed–Solomon (4+2) erasure coding across 6 nodes, quorum writes (5/6) and reads (4/6), per-block CRC32C bit-rot detection, and self-healing (heal-on-read + background scrubber).
- Chaos-tested with **30,000 acknowledged objects** (3 seeded runs × 10,000 keys) while killing up to 2 of 6 nodes, pausing peers, inducing ENOSPC, and corrupting 1% of stored shards: **0 acknowledged objects lost**, **0 corrupted reads**, **0 resurrected deletes**, and **1,794 flipped shards restored**; verified with the AWS CLI v2 and AWS SDK for Java v2 (including 100 MiB multipart and ranged GETs).
- Benchmarked with MinIO `warp` on Linux NVMe (4-vCPU AMD EPYC 9V45, 6-node 4+2 cluster behind HAProxy): **93.0 MiB/s PUT** (**52.4% of MinIO**) and **965.0 MiB/s GET** (**59.6% of MinIO**) on 64 MiB objects; degraded reads sustain **865.9 MiB/s** (**89.7% of healthy throughput, 0 errors**) with 2 of 6 nodes down; **1.501×** storage overhead vs 3× replication; full **10 GB** wiped-node rebuild in **81.7 s** (**122.4 MB/s**).

## Compact 1-line summary (for project header / portfolio)

> S3-compatible distributed object store in Java 25: Reed–Solomon (4+2) erasure coding across 6 nodes, quorum writes (5/6) and reads (4/6), CRC32C bit-rot detection and self-healing. Chaos-tested across 30,000 objects while killing 2 of 6 nodes and corrupting 1% of shards: 0 lost, 0 corrupted bytes served, 1,794 flipped shards healed. 965.0 MiB/s GET / 93.0 MiB/s PUT in MinIO `warp` (59.6% / 52.4% of MinIO on the same 4+2 setup; 89.7% GET with 2 nodes down).

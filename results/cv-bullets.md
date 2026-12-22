# Stash — CV bullets (measured numbers only)

Every number below comes directly from committed runs in [`results/compat.md`](compat.md), [`results/chaos.md`](chaos.md), and [`results/bench.md`](bench.md).

## Ready-to-use CV bullets

- Built **Stash**, an S3-compatible distributed object store in **Java 25** (Jetty 12 virtual threads): Reed–Solomon (**4+2**) erasure coding across 6 nodes, quorum writes (**5/6**) and reads (**4/6**), per-block **CRC32C** bit-rot detection, SigV4 authentication (including streaming chunks and trailers), multipart uploads, ranged GETs, and self-healing (heal-on-read + background scrubber).
- Chaos-tested across **30,000 acknowledged objects** (3 seeded runs × 10,000 keys) while killing up to **2 of 6 nodes**, pausing peers, inducing ENOSPC, and flipping bytes in **1%** of stored shards: **0 acknowledged objects lost**, **0 corrupted reads**, **0 resurrected deletes**, and **1,794 flipped shards restored**; verified against the real **AWS CLI v2** and **AWS SDK for Java v2** (including 100 MiB multipart uploads).
- Benchmarked with MinIO `warp` on Linux NVMe (6-node 4+2 cluster behind HAProxy vs MinIO `EC:2` on identical hardware): **759.2 MiB/s GET** (**63.2% of MinIO**) and **91.8 MiB/s PUT** (**52.9% of MinIO**) on 64 MiB objects; degraded reads sustain **685.0 MiB/s** (**90.2% of healthy throughput, 0 errors**) with **2 of 6 nodes down**; **1.501×** storage overhead vs 3× replication; full **10 GB** wiped-node rebuild in **81.7 s** (**122.4 MB/s**).

## Compact 1-line summary (for project header / portfolio)

> S3-compatible distributed object store in Java 25: Reed–Solomon (4+2) erasure coding across 6 nodes, quorum writes (5/6) and reads (4/6), CRC32C bit-rot detection and self-healing. Chaos-tested across 30,000 objects while killing 2 of 6 nodes and corrupting 1% of shards: 0 lost, 0 corrupted bytes served, 1,794 flipped shards healed. 759.2 MiB/s GET (63.2% of MinIO) / 91.8 MiB/s PUT (52.9% of MinIO) in MinIO `warp`, sustaining 90.2% GET throughput with 2 nodes down.

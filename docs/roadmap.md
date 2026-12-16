# Stash roadmap

The whole path from today's single-node S3 server to the finished distributed store.
No deadlines: we build each slice until it is correct, safe and explained, then ship it.

Sources: `1-stash.md` (design), `agent-brief-stash.md` (rules), the 10 Dec status doc, and our talks.
Where they disagree, the newest decision wins and is logged in `docs/hld.md` → Decisions.

---

## 1. Where we are

**Done (single node):** Jetty 12 on virtual threads, yaml config, Docker Compose with 6 nodes + HAProxy,
S3 routing, S3 XML errors, local disk storage (new data file + atomic `meta` rename + striped locks),
aws-chunked bodies, CreateBucket, DeleteBucket, ListBuckets, PutObject, GetObject, HeadObject,
DeleteObject, ListObjectsV2, step-by-step logs, `docs/how-stash-works.md`,
durable saves + startup recovery (A1), upload integrity checks (A2a), failure handling with one
ErrorHandler (A2b), CI on every pull request.

**Not done:** everything distributed (erasure, cluster, coordinator, quorums, healing),
SigV4, multipart, ranged GET, and all the proof (chaos, compatibility, benchmark).

**Gaps found in the done part:**

| Gap | Risk | Status |
|---|---|---|
| No fsync of folders after rename, mkdir or delete | Power loss can undo a write the client was told succeeded | fixed (A1) |
| Crash leftovers (`meta.tmp-*`, data files no label points to) are never cleaned | Disk slowly fills with garbage | fixed (A1) |
| PUT doesn't check the byte count against `Content-Length` / `x-amz-decoded-content-length` | A cut-off upload could be stored as a complete object | fixed (A2a) |
| `Content-MD5` header is ignored | A corrupted upload is accepted | fixed (A2a) |
| aws-chunked trailer checksums are skipped | Corrupted chunks are accepted | fixed (A2a); chunk *signatures* wait for F1 |
| No key length limit (S3: 1024 bytes) | Huge keys in memory, logs and labels | fixed (A2a) |
| ListObjects loads every label of the bucket into memory | Memory grows with bucket size | open (D5) |
| Delete removes files at once | Breaks once healing exists: deleted objects come back (needs tombstones) | open (D3) |
| `/health` always says OK | HAProxy sends traffic to a node that can't do its job | open (C3) |

---

## 2. The rules every slice must keep

These are the distributed-systems rules. A slice that breaks one is not done.

**Atomic (all or nothing)**
- An object is visible only after it is committed on at least the write quorum (5 of 6). Never half-visible.
- Every write goes tmp file → fsync file → atomic rename → fsync folder.
- A failed write cleans up after itself. Anything a crash leaves behind is cleaned up by recovery or the scanner.

**Durable**
- Never reply "saved" before the bytes and the label are fsynced on enough nodes.

**Correct bytes**
- Every shard block carries a CRC32C. Every read checks it. Bytes that fail a check are never sent to a client.
- The ETag is checked end to end (MD5 of what the client sent).

**Consistent**
- Every write gets a version id (time + random UUID). The newest version that enough nodes hold wins.
- Deletes write a tombstone version; they don't just remove files.
- Concurrent writes to one key through two coordinators: the later version id wins. This is not linearizable, and the README says so.

**Bounded (no memory leaks, no runaway work)**
- Never hold a whole object in memory. Stream in 1 MiB blocks, reusing buffers.
- Every stream, file and HTTP body is closed on every path, including errors and client disconnects.
- Every queue, pool and wait has a limit: request size, key length, header size, timeouts, repair queue, and how many requests run at once.

**Safe (security)**
- Treat everything from a client as hostile: validate names, sizes and encodings. Escape what goes into XML and logs.
- Keys never become file paths (they are hashed). Bucket names are validated.
- The internal node-to-node API is authenticated with a shared secret and is not reachable through HAProxy.
- Secrets come from env vars or config files that are not in git. Compare signatures in constant time.
- Error messages never leak stack traces or file paths.

**Retry-safe**
- Internal calls can be retried: writing the same shard version twice, or committing or deleting twice, must not do harm.
- HAProxy retries failed connects only, never a request that may have been half sent.

**Observable**
- Every step logs one readable line, and important counts become metrics (shards healed, degraded reads, quorum failures).

---

## 3. How to thicken a slice

Each slice starts thin (happy path) and is only finished after the checklist below.
We go through it at the plan step (what applies) and at review (what was done).

| Layer | Questions |
|---|---|
| **Correct** | Does it match S3 behaviour (status codes, XML, headers)? Checked against the AWS docs and the real `aws` CLI? |
| **Reliable** | What happens if a node dies before, during, after? If the process crashes at each line that touches disk? If the client disconnects? If a retry arrives twice? |
| **Accurate** | Are sizes, checksums and versions checked, not trusted? |
| **Efficient** | Streaming? Buffers reused? Calls to the 6 nodes in parallel? Any per-request work that grows with bucket size? |
| **Secure** | Which input crosses a trust boundary here? Is it validated and bounded? Is anything leaked in errors or logs? |
| **Clean** | What does this slice leave behind on failure, and who removes it? |
| **Observable** | Log lines for each step; metrics for counts that matter. |
| **Tested** | Unit tests, then failure tests (crash states, dead nodes, bad bytes), then the real `aws` CLI. Tests first. |
| **Documented** | Decision one-liners in `hld.md`, the slice's LLD notes, `how-stash-works.md` updated, `PROGRESS.md` entry. |
| **Explainable** | Can you explain every line and why? For the core parts (quorums, commit, erasure layout, healing) you co-write the code. |

---

## 4. The path

Each phase builds on the one before. Slices inside a phase are done in order.
"Thicken" lists the extra work that makes a slice reliable, accurate, efficient and safe.

**Order (decided 16 Dec 2026):** main features first, hardening after.

```
A1, A2a, A2b, CI, B1 (done)  →  B2–B4  →  C  →  D1–D5  →  E  →  F  →  Hardening  →  G  →  H  →  later: own Reed-Solomon library
```

The goal is one request working end to end across the cluster as early as possible. Single-node polish
(repeated headers, the bucket race, server limits, log safety, small S3 gaps) moves to the Hardening phase.
Distributed atomicity does **not** move: how a PUT stays consistent across 6 nodes (quorum, prepare/commit,
versions) is designed into phase D itself, because bolting it on later would mean rewriting PUT and GET.

### Phase A — Make the single node solid

The base everything else stands on. Every later slice reuses this storage code.

**A1. Durability and crash recovery**
- Thin: fsync the folder after the `meta` rename, after creating object and bucket folders, and after deletes.
- Thicken:
  - a startup recovery scan that removes `meta.tmp-*`, data files no label points to, and empty folders. It runs before the port opens, so no upload is live and no grace period is needed; the phase E scanner will need one;
  - crash-state tests for every point between "data written" and "label renamed";
  - a check that folder fsync works on Linux (Docker) and macOS (tests). On macOS, fsync doesn't flush the drive's own cache (`F_FULLFSYNC` would). Linux is the target.
- Done when: every crash state leaves either the old version or the new one, and recovery removes the leftovers.

**A2. Request limits and leak audit**

A2a and A2b are done. A2a-fix, A2-race, A2c and A2d moved to the Hardening phase (see the order above);
their plans stay here. One theme per slice.

- A2a, upload integrity (done):
  - header checks before the body is read: length required (`MissingContentLength` 411), at most 5 GiB (`EntityTooLarge`), `Content-MD5` well formed (`InvalidDigest`), one `x-amz-checksum-*` header or trailer, well formed (`InvalidRequest`);
  - byte checks while streaming, verdict before the label switch: bytes vs declared length (`IncompleteBody`), `Content-MD5` (`BadDigest`), `x-amz-checksum-crc32`/`crc32c`/`crc64nvme`/`sha1`/`sha256` as header or aws-chunked trailer (`BadDigest`), a hex `x-amz-content-sha256` (`XAmzContentSHA256Mismatch`);
  - the key length limit is 1024 bytes of UTF-8 (`KeyTooLongError`), for every operation;
  - a refused upload keeps the old version and leaves no file behind, also when the client hangs up mid-body.
- A2a-fix, repeated headers (input checks, left over from A2a):
  - a header that must appear once (`Content-MD5`, `x-amz-checksum-*`, `x-amz-content-sha256`, `x-amz-trailer`, `x-amz-decoded-content-length`) is refused when sent twice; today only the first value is read.
- A2-race, a deleted bucket can come back (isolation, not error handling):
  - a first upload checks the bucket exists, DeleteBucket then succeeds on the still-empty bucket, and the upload recreates the bucket folder;
  - fix: an upload creates only its own object folder, never the bucket folder; if the bucket is gone the upload gets `NoSuchBucket`;
  - test: two threads racing "first upload" against "delete bucket" many times; a deleted bucket never holds an object afterwards;
  - D4 (buckets cluster-wide) meets the same race at cluster scale.
- A2b, failure handling: when a request fails, react correctly and leave nothing behind:
  - three kinds of failure, each with its own reply and log: client mistake (4xx, INFO), client gone (no reply, INFO, no stack trace), our fault (500, ERROR with stack trace);
  - a cleanup failure never hides the original error;
  - a failed label switch removes the new data file at once, unless the label already points to it;
  - a data file that doesn't match its label is caught before sending (500, "corrupt object"); if a download still breaks midway, the connection is cut so the client sees a failed download, never a short "complete" one;
  - tests: hang-ups mid-upload and mid-download, open file count back to baseline after many failed requests, the hang-up test waits for the data file before disconnecting.
- A2c, server limits:
  - Jetty limits: header size, idle and request timeouts (slowloris);
  - a cap on requests running at once (`QoSHandler`, 503 `SlowDown`).
- A2d, safe and traceable logs:
  - client values (keys, paths, queries) are escaped in log lines, so a key with a line break can't fake a log line;
  - every request gets an id, sent as `x-amz-request-id` and in error XML, and printed on its log lines.
- Done when: a hostile or broken client can't make the node store wrong data or leak resources, and every failure is traceable.

**A3. Ways of working**
- Done: conventional commits (`feat(storage): …`).
- Done: GitHub Actions (`.github/workflows/ci.yml`) runs `mvn verify` (all tests + the jar) on Linux, Java 25,
  for every pull request into `main` and every push to `main`. Read-only permissions, actions pinned to a commit,
  15-minute timeout, test reports attached when a run fails.
- Moved to Hardening: `docs/hld.md` (components, flows, failure model, Decisions section), `PROGRESS.md`,
  `docs/lld/` per module.

**A4. Small S3 gaps** (moved to Hardening)
- HeadBucket.
- User metadata (`x-amz-meta-*`) stored and returned.
- `Content-Type`, `Cache-Control` and similar headers kept.

### Phase B — Erasure coding and checksums, on one node

Build and prove the hard storage logic with 6 local folders standing in for 6 nodes.
The network comes later, so bugs here are storage bugs, not network bugs.

**B1. Erasure codec** (done)
- `dev.stash.erasure.ErasureCodec`: Reed-Solomon 4+2, 1 MiB blocks. Each block becomes 4 data shards (plain slices,
  so a healthy read needs no math) + 2 parity shards of 256 KiB; any 4 give the block back.
- Library: Backblaze JavaReedSolomon (MIT) is not on Maven Central, so its source is copied unchanged into
  `com.backblaze.erasure` from commit `d3c481d` (every file's git hash matches upstream).
- Streaming with reused buffers (about 2.5 MiB per upload, any object size); `readNBytes` so slow networks still give full blocks.
- The last block is padded only to a multiple of 4 (a 10-byte object takes 18 bytes on disk, not 1.5 MiB);
  the real length comes from the label (B3). An empty object is zero blocks.
- Tests: all 6 ways to lose 1 and all 15 ways to lose 2, a clear `NotEnoughShardsException` when 3 are lost,
  random round trips, a shared codec across 8 threads, and a pinned parity hash so shards on disk stay readable after any upgrade.
- Speed (one core, laptop): encode about 840 MB/s, rebuild with 2 lost about 840 MB/s.

**B2. Shard file format and CRC32C**
- Thin: a byte layout written down in `docs/lld/erasure.md`. A header (magic, format version, k, m, block size, shard index), then for each block a CRC32C and the shard bytes.
- Thicken:
  - reads check the CRC per block, so a bad block is found without reading the whole file;
  - a format version so the layout can change later;
  - tests that flip bits and cut files short.

**B3. Label format v2 (`meta.json`)**
- Fields: format version, version id, size, ETag, content type, user metadata, modified time, erasure (k, m, block size, this node's shard index, the node order), parts list, a tombstone flag.
- Thicken: unknown fields are rejected or kept as the design says; tests for reading old labels (or a clear migration decision).

**B4. ErasureStore over 6 local folders**
- Thin:
  - PUT streams blocks → 6 shard writers (tmp files) → commit all;
  - GET reads 4 data shards, checks CRCs, and decodes with parity when one is missing or bad.
- Thicken:
  - a `ShardStore` interface, with a local version now and a remote one in Phase C. The same coordinator code works for both;
  - parallel shard writes;
  - a bit-rot test (flip a byte in one shard: GET still returns the right bytes and logs the bad shard);
  - 2 folders deleted: GET still works.
- Done when: the single node stores every object as 6 checksummed shards and survives losing any 2 folders.

### Phase C — The cluster

**C1. Membership and placement**
- Static list of 6 nodes in config (id + internal address).
- Placement: node order rotated by `hash(bucket/key)`, so parity doesn't always sit on the same nodes.
- Thicken: config validation (6 unique nodes, this node in the list); tests that placement is stable and evenly spread.

**C2. Internal shard API**
- Thin:
  - `PUT /internal/shard` streams into a tmp file;
  - `POST /internal/commit`;
  - `GET /internal/shard` (whole shard or a block range);
  - `GET /internal/meta`, `GET /internal/list`, `DELETE`.
  - Clients use `java.net.http.HttpClient` with streamed bodies.
- Thicken:
  - a separate port that is not in HAProxy;
  - an HMAC signature on every call with a shared secret and timestamp (replay window);
  - connect and per-read timeouts;
  - every call can be retried (keyed by version id);
  - response bodies always fully read or closed (leak rule);
  - a "recently failed" mark per peer so a dead node doesn't cost a timeout on every request.

**C3. Real health**
- `/health` means "this node can coordinate": its disk is writable and it can reach at least 5 nodes.
- HAProxy uses it to send requests only to nodes that can coordinate.

### Phase D — The coordinator (the core; co-written)

**D1. PUT with write quorum**
- Thin: new version id → stream blocks → encode → send shard i to node i in parallel → each node writes a tmp file → when 5 confirm, send commit → when 5 have committed, reply 200 with the ETag.
- Thicken:
  - fewer than 5 means abort and delete the tmp files, then 503;
  - backpressure, so the slowest node sets the pace and nothing piles up in memory;
  - checks on `Content-Length` and MD5;
  - what happens if the coordinator dies mid-write (orphan tmp files are removed by age; a version committed on fewer than 4 nodes is never visible);
  - a failure test for each row of the failure table in `hld.md`.

**D2. GET / HEAD with read quorum and degraded reads**
- Thin:
  - read labels from all nodes in parallel;
  - pick the newest version held by at least 4;
  - stream the 4 data shards; if one is missing or fails its CRC, fetch parity and decode.
- Thicken:
  - read ahead a few blocks for speed;
  - hedged reads (if a node is slow, ask parity instead);
  - every bad shard reported for healing;
  - client disconnect closes all shard streams;
  - tests with 1 or 2 nodes down and with bit rot.

**D3. DELETE with tombstones**
- A delete writes a tombstone version to the quorum; reads that see it as newest return 404.
- Deleting twice is fine.
- Tombstones are removed by the scanner after a grace period.

**D4. Buckets across the cluster**
- Create, delete, head and list buckets on all nodes with quorum.
- DeleteBucket fails if any node still holds a live object.
- Thicken: half-created buckets (created on 3 nodes) are fixed by retry or the scanner.

**D5. Merged listing**
- Each node lists its labels from the marker with a limit. The coordinator merges the sorted streams, applies the version quorum and tombstones, and reuses `ListPage`.
- Thicken: no full-bucket load in memory; tests that the listing matches single-node behaviour with 2 nodes down.

**D6. Consistency write-up**
- In `hld.md`: what is guaranteed (reads survive 2 node failures, writes survive 1, acknowledged writes are never lost), what isn't (linearizable writes to one key), and why.
- Stretch: a namespace lock per key.

### Phase E — Healing

**E1. Heal-on-read**
- After a degraded read, a bounded queue (no duplicates) rebuilds the missing or bad shard and writes it back.
- Thicken: never overwrite a newer version (compare version ids); metrics for shards healed.

**E2. Background scanner**
- Slowly walks every object: compares versions across nodes, rebuilds missing shards, checks CRCs (scrub), removes old versions, tombstones past their grace period, orphan tmp files and abandoned uploads.
- Thicken: rate limit; never touches versions younger than the grace period, so it can't fight live writes; survives restart.

**E3. Node comes back**
- A node that was down catches up through the scanner. Test: stop a node, write 100 objects, start it, wait, check all its shards are back.

### Phase F — The rest of S3

**F1. SigV4**
- Header auth: canonical request, string-to-sign, HMAC chain, 15 min clock skew, `x-amz-content-sha256`.
- Streaming chunk signatures (`STREAMING-AWS4-HMAC-SHA256-PAYLOAD`) and the trailer signature. (Trailer checksums are already checked since A2a.)
- Access keys from config/env.
- `SignatureDoesNotMatch` and `AccessDenied`. Constant-time compare.
- Tested with the AWS SDK v2 and the `aws` CLI.

**F2. Ranged GET**
- `Range: bytes=a-b` → 206 + `Content-Range`. Only the needed blocks are read. `InvalidRange` for bad ranges.

**F3. Multipart upload**
- Create, UploadPart, Complete, Abort (ListParts if needed).
- Each part is erasure-coded. Complete writes one label listing the parts.
- ETag is `md5(md5s)-N`. Ranged GET works across parts.
- The scanner cleans up abandoned uploads.
- Needed because the `aws` CLI switches to multipart above 8 MB.

**F4. Undecided extras** (decide later)
- Configurable k+m (4+2, 3+3, 8+4) with quorums derived from it.
- Small-object packing into ~64 MB segments with an index and compaction (links to the Apache James compaction work).

### Hardening — after the features, before the proof

Single-node polish, picked up once one request works end to end across the cluster:

- A2a-fix (repeated headers), A2-race (deleted bucket can come back), A2c (server limits), A2d (safe and
  traceable logs): plans in Phase A above.
- The rest of A3: `docs/hld.md`, `PROGRESS.md`, `docs/lld/`.
- A4: HeadBucket, user metadata, kept headers.
- Concurrency tests for every write path (two writers on one key, write vs delete, write vs DeleteBucket),
  now on the distributed paths too.
- D6 consistency write-up, if not already written with phase D.

### Phase G — Proof

**G1. Integration suite**
- AWS SDK v2 tests against the 6-node Compose cluster: every supported operation, healthy and with nodes stopped.

**G2. Compatibility**
- `aws` CLI script, rclone, a subset of Ceph `s3-tests` → `results/compat.md` with pass rates.

**G3. Chaos**
- Harness with a seeded fault schedule:
  - `kill -9` during PUT;
  - `docker pause`;
  - Toxiproxy latency and partitions;
  - disk full;
  - bit rot in shard files.
- Checker: every acknowledged write reads back with the right SHA-256, no acknowledged write is lost, and no deleted object comes back. 503s are allowed; data loss is not.
- Result: `results/chaos.md` with the seed, commands and hardware.

**G4. Benchmark**
- MinIO `warp` put, get and mixed. Throughput and p50/p99 with the cluster healthy, 1 node down and 2 nodes down. Same run against MinIO on the same hardware.
- Result: `results/bench.md`.

**G5. Metrics** (stretch)
- Micrometer + Prometheus + Grafana.

**G6. Apache James on Stash** (stretch)
- James's S3 blob store pointed at Stash.

### Phase H — Ship

- `how-stash-works.md` updated for the cluster.
- README: pitch, diagram, run-in-1-minute, supported S3 subset, results tables, limitations (HAProxy is a single point of failure, writes to one key are not linearizable).
- Blog post. CV bullets with measured numbers only (`[X]` until a committed command produced it). Interview quiz.

### Later — own Reed-Solomon library (stretch)

Replace the copied Backblaze code with our own GF(2⁸) Reed-Solomon, published as a separate small library just for Stash.

- Same calls as today (`encodeParity`, `decodeMissing`), so `ErasureCodec` only swaps what it calls.
- Must produce **byte-identical parity** to the Backblaze code (the pinned hash test in `ErasureCodecTest` proves it),
  or objects already on disk can't be read.
- Thicken: table-driven GF multiply, a speed comparison against Backblaze, property tests against the copied library.

---

## 5. Out of scope

Object versioning as an S3 feature, IAM and bucket policies, encryption, lifecycle rules, presigned URLs,
adding or removing nodes (rebalancing), more than one erasure set, cross-region replication, TLS
(the README will say to put it behind a TLS proxy).

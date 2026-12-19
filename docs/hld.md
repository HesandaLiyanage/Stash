# Stash architecture

```text
CLI / SDK / warp
      │ signed S3 request
      ▼
HAProxy :9000 ── GET /health ──► a … f
      │ least connections
      ▼
Jetty → NodeHandler → SigV4 → Router → bucket / object / multipart actions
              │                                      │
              └── ErrorHandler ◄────────────── Coordinator
                                                 │   ▲
               ┌─────── one local ShardStore ────┤   └── scrubber + repair queue
               │                                 └── five remote ShardStores
               ▼                                               │
            LocalStore ◄──── authenticated /internal/shard ◄───┘
               │
          node volume
```

Every node runs the same process. The order of the six configured endpoints identifies physical slots a through f. Changing that order changes placement. The gateway refuses the internal path. Each internal call needs a shared secret and names the intended member. Probes check the replying member. A stale address can reach a live peer after Docker reallocates an IP. A mismatched target returns 421 before opening the staging file. Without that check, two pieces for one upload could share a temporary filename and a valid CRC could cover the wrong piece. The network is trusted for confidentiality. Put TLS in front of the gateway before crossing an untrusted network.

## Operations

**Upload.** After signature and upload header checks, a coordinator checks the peer count and reads labels. It picks an ID above the versions it observed. A single pass over the client stream computes the object MD5, validates the supplied checksums and feeds the codec. Each peer consumes a bounded pipe and syncs its prepared file. Five durable prepares allow publication. Under a local lock, each peer rejects an older ID, moves the prepared data into place, syncs the directory, writes and syncs a temporary label, then atomically replaces the current label and syncs again. On overwrite, a hard link preserves the prior label until the coordinator settles the switch. Below four confirmed publications the coordinator requests rollback. A coordinator crash during a three-to-three split can still leave the key unavailable. Five commits allow a success reply. A failed response can leave a visible object. Clients should reconcile before retrying an ambiguous write.

**Download.** The coordinator collects labels, validates the placement and groups labels by all version-wide fields. Four matching labels can identify at most one version in a set of six. A matching tombstone gives 404. Conflicting votes below quorum give 503. A small read can use bytes in the label response. Larger reads use a data stream per required shard. Each piece passes CRC32C before use. The reader starts parity streams at the damaged block and prefetches the first result before sending headers. Failure after headers closes the connection. Range offsets refer to original object bytes.

**Namespace.** Create and delete fan out with five required responses. Listings merge by key and sort by Unicode code point, which preserves valid UTF-8 byte order. The coordinator materializes candidate labels in memory. A tombstone occupies the current label and has no payload. Object directories are created one level at a time to avoid recreating deleted parent buckets.

**Multipart.** A reserved key prefix containing a NUL separates staging from API-visible names. The marker binds the upload ID to the bucket and key hash. Parts go through normal quorum writes. Completion checks increasing part numbers, minimum nonfinal size and ETags. It reopens the selected versions in sequence and streams them into a single object. The final label includes part lengths and the multipart ETag. The extra read and write avoid part lookups on GET. Cleanup removes staging objects via tombstones. A crash can leave abandoned uploads.

**Healing.** A degraded read submits the exact version and destination. The local scrubber checks data and parity directly. The first reachable node in configuration order compares inventories and queues missing versions. This choice reduces redundant scans and confers no write authority. A worker rereads the chosen version, re-encodes it and publishes one shard. A stale job cannot replace a higher ID. Duplicate discovery and restart can affect metric counters. A repaired file is independently checked by the chaos runner.

## Failure model

|Event|Observable outcome|
|---|---|
|One node unavailable|A write needs every remaining node. A fully distributed read has a spare piece.|
|Two unavailable|A fully distributed read needs every remaining piece. New writes fail.|
|Three unavailable|The coordinator cannot obtain read or write quorum.|
|Client disconnect or bad checksum|The prepare path aborts. A crash can leave temporary files until restart.|
|Connection drop after a commit|The client cannot infer whether the operation took effect.|
|Two concurrent PUTs|Nodes compare IDs independently. A lower ID can lose even if its request finishes later.|
|Gateway outage|The public endpoint is unavailable.|
|Bad CRC on a surviving shard with two peers down|A block with only three valid pieces is unavailable. Recovery needs another good piece.|

**An important limit on the claim.** A five-node write and four-node read can intersect in only three places. Suppose F misses a write and returns without catching up. If A and B fail immediately, only C, D and E have the new version. Four are required. A successful write cannot guarantee arbitrary subsequent two-node loss until the sixth shard exists. A stricter acknowledgement rule would sacrifice writes during a single outage. The implementation keeps the specified five-node write rule. Host and VM failures can also affect every volume at once.

## Decisions

- Use one Java 25 process per node, Jetty core handlers and virtual threads for blocking I/O.
- Use systematic Reed-Solomon with four data and two parity pieces, one MiB per block and padding only to a multiple of four.
- Preserve the vendored Backblaze code and pinned parity digest.
- Rotate the physical node order by the Java hash of bucket, slash and key.
- Use big-endian CRC32C on each piece and keep identity in the properties label.
- Use a time component and a random UUID for version IDs. Advance past observed IDs to handle clock ties.
- Require five durable writes and four matching reads. Provide no distributed namespace lock.
- Collect tombstones after a day only when all six members report the same deletion. Each member rechecks the version under its key lock before removing the label.
- Reject direct access to internal RPCs at HAProxy and authenticate peers at Jetty.
- Keep the six-folder local mode for storage regression tests. Its recovery can roll forward interrupted label switches using durable shard files.
- Use HAProxy least connections, health checks and connect retries. Avoid replay of an upload after its body has started.
- Limit concurrent S3 handlers separately from internal traffic so coordination can still progress.
- Prefer conservative failure when integrity or version agreement cannot be established.


# How Stash works

Follow a photo named `trips/lake.jpg` from a laptop to the cluster and back.

## Upload

```text
aws s3 cp lake.jpg s3://photos/trips/lake.jpg
  → HAProxy
  → one of six Jetty nodes
  → signature, route, size and checksum checks
  → coordinator
  → parallel writes to six volumes
```

The endpoint override points the CLI to localhost. HAProxy picks a healthy server with few active connections. That server coordinates this request. A later download can land on a different server.

[NodeHandler](../src/main/java/dev/stash/api/NodeHandler.java) checks the signature before dispatch. [Router](../src/main/java/dev/stash/api/routing/Router.java) preserves literal plus signs and decodes percent escapes. A key can contain slashes or dots because only its SHA-256 digest becomes a directory name.

[UploadRequest](../src/main/java/dev/stash/api/upload/UploadRequest.java) checks the declared size and digests before reading. Its stream verifies the actual length and checksums. A signed chunk also authenticates the previous chunk signature. Tampering with a late chunk prevents publication of the entire object.

[Coordinator](../src/main/java/dev/stash/cluster/Coordinator.java) checks that enough peers can participate. It feeds the incoming photo into [ErasureCodec](../src/main/java/dev/stash/erasure/ErasureCodec.java). Each full MiB becomes four quarters and two parity pieces. Changing the key rotates which node gets the first quarter.

```text
block          D0      D1      D2      D3      P0      P1
                 ↓       ↓       ↓       ↓       ↓       ↓
node slots     rotated by hash(photos/trips/lake.jpg)
on disk        [CRC32C][piece] [CRC32C][next piece] …
```

Each peer syncs its prepared file. Once enough peers have done that, the coordinator asks them to install the new label. A label records the original size, content type, ETag, placement, shard index, coding settings and version. A successful PUT needs five published labels. Until a peer switches labels, its readers still open the previous version.

For multipart uploads, the client sends parts separately. Stash keeps them under the upload ID. When the client completes the upload, Stash validates its ordered list, streams the chosen parts into the final object and stores their lengths. The multipart ETag uses the MD5 of the concatenated binary part digests and a suffix giving the part count.

## Download a slice

```sh
aws s3api get-object --bucket photos --key trips/lake.jpg --range bytes=1048575-1048577 slice.bin
```

This request asks for the final byte of one block and the first two bytes of the next. [ShardInput](../src/main/java/dev/stash/cluster/ShardInput.java) uses the label to locate those blocks. Each full shard record occupies four checksum bytes plus one quarter MiB. The last record can be shorter.

When the data pieces pass their CRCs the reader concatenates them. If a piece fails, the reader opens parity from that block and reconstructs the missing data. If fewer than four valid pieces remain, it refuses the read or cuts an already started response. A worker repairs damaged files in the background. It checks the version again before writing so an intervening overwrite wins.

## Delete and restart

DELETE writes a newer label with a tombstone. A peer returning with an old photo cannot win against four matching tombstones. The scanner compares labels and copies missing deletion records. Restart removes leftover temporary writes locally. The [design notes](hld.md) explain the difference between a five-node acknowledgement and six-way redundancy.

The CLI smoke test and measured operation matrix are in [the compatibility report](../results/compat.md).

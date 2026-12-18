# Stash interview notes

## 1. Erasure coding and replication

```text
                 ┌─ copy A
whole object ────┼─ copy B                 read any copy
                 └─ copy C

one block ──► D0  D1  D2  D3  P0  P1      read any four
```

Each parity piece is a linear combination of the four data pieces over a finite field. Reed-Solomon gives the decoder independent equations for every allowed set of survivors. The systematic form leaves the original data pieces untouched, so the healthy case is a concatenation.

**Why does the ideal payload overhead equal 1.5?** Six equal pieces occupy six quarters of a block. Three full copies occupy three blocks. Allocated disk space also includes padding, CRCs, labels, directories and filesystem allocation units.

**What does a rebuild cost?** For one missing quarter, read four quarters and write one. The current worker decodes the object and re-encodes the target. A replica could be copied from a single source.

**What if three pieces are unavailable?** Only three equations remain for four unknowns. Return an error. Corrupt pieces count against the same redundancy budget as missing disks.

---

## 2. Five writes, four reads

```text
node             A   B   C   D   E   F
write            ✓   ✓   ✓   ✓   ✓   ·
later read       ·   ·   ✓   ✓   ✓   ✓
intersection             ✓   ✓   ✓
```

Quorum intersection helps locate a version. Decoding needs four distinct valid pieces of that version. A read asks all peers in parallel because the first four replies might include stale data.

**Why accept five?** It allows the service to continue ingesting data during one outage and keeps one spare piece among those that acknowledged.

**Is intersection sufficient to reconstruct?** No. The example has only three matching pieces. A missing sixth write must heal before the system can tolerate arbitrary loss of two of the original five.

**How can the guarantee be strengthened?** Require all six durable acknowledgements before returning success or redesign placement and redundancy. The former makes a single failure block PUT.

---

## 3. A node dies mid-write

```text
read client ─► encode ─► prepare streams ─► count seals ─► switch labels ─► reply
                             ×                  ≥5               ≥5
```

A coordinator starts a bounded pipe for each destination. Closing the client stream early fails upload verification. A peer seals its staged bytes before publication. Each local label rename is atomic. The set of renames across peers has no single atomic commit point.

**What happens when one peer fails early?** Its pipe fails. If the other five prepare and publish, the request can succeed. Fewer successful peers cause a 503.

**What if the coordinator dies after five commits?** A client can lose the response to a write that is already readable. A HEAD or GET reconciles the outcome.

**Where can split publication hurt?** A three-way split can leave neither label group readable. The local six-folder implementation uses durable shards to settle a split at startup. The distributed scanner requires a readable source version. A durable distributed commit record would improve this case.

---

## 4. Detecting bit rot

```text
disk  ─►  checksum | piece  ─►  recompute CRC32C
                                ├─ match ─► use
                                └─ mismatch ─► erasure ─► parity ─► repair
```

Parity reconstructs known erasures. An undetected bad piece could poison reconstruction. Validation must happen before decoding or emitting the affected block.

**Why one checksum per piece?** A range read can authenticate the relevant disk bytes without reading an entire shard. Damage to different blocks can use different recovery sets.

**What if the checksum is damaged?** The comparison fails exactly as it does for damaged data. Both are rebuilt together. CRC32C is intended for accidental corruption and has collisions.

**Why prefetch a block?** An early failure can still return an HTTP error. Once the server has sent headers and body bytes it must terminate the stream on failure. A client must verify that the declared length arrived.

---

## 5. Selecting a version without a database

```text
labels   A:v2   B:v2   C:v2   D:v2   E:v1   F:?
                   │
         group all common fields ─► v2 has four votes
```

The version name combines a time component and a UUID. A coordinator advances past observed versions. Every disk stores the same metadata apart from its shard index. A tombstone is a version carrying deletion evidence.

**Why compare more than filenames?** A damaged length can shorten a read even if every piece still passes its CRC. Metadata agreement protects the interpretation of the bytes.

**Why validate placement?** A correct piece in the wrong matrix column produces a different result. The checksum does not encode the shard position.

**Can a stale peer resurrect a delete?** One stale vote cannot beat a tombstone quorum. An under-quorum result remains uncertain. Discarding deletion evidence too early would make stale data dangerous.

---

## 6. Concurrent writers

```text
writer A ─► coordinator C ─► observe V ─► propose X ─┐
                                                     ├─► peers compare IDs
writer B ─► coordinator D ─► observe V ─► propose Y ─┘
```

A local lock protects a filesystem operation on one node. It cannot serialize decisions made simultaneously by different coordinators. Timestamps and UUIDs define an order without establishing a global real-time history.

**What happens when two IDs collide in time?** Lexicographic UUID order breaks the tie. The greater ID can supersede an earlier publication.

**What might a reader see during the race?** A readable older group, a readable newer group, or an error while neither group reaches quorum. It must never combine groups.

**What would a namespace lock require?** A consensus-backed owner for the bucket and key, fencing tokens checked on every publication, and a read protocol that observes committed ownership changes. A lease alone cannot stop a paused former owner.

---

## 7. Repair and live writes

```text
bad piece at V ─► bounded queue ─► re-read V ─► encode target ─► install if current ≤ V
                                              newer V' wins ─► discard
```

Read repair handles popular objects. Local scrubbing reads parity and cold objects. A peer compares inventories to find versions entirely absent from another node.

**Why queue a version?** A key may be overwritten while work waits. The job must check that it is rebuilding the same object it diagnosed.

**What if an overwrite finishes during repair?** Publication compares IDs under the same local lock. The older job cannot supersede the newer label.

**How do we prove that repair finished?** Save each selected shard digest before the fault, flip its bytes and check that the same file returns to its old digest. A successful client GET alone can mean the decoder successfully masked the fault.

---

## 8. Adding another node

```text
placement epoch E       [a b c d e f]
                 copy + verify  ↓
placement epoch E+1     [a b c d e f g]
```

Changing the hash modulus immediately would send existing lookups to the wrong slots. The implementation fixes the membership at startup. Growth would need a migration protocol.

**Can a seventh node just receive one piece?** A spare can replace a failed slot. Increasing the width of the code changes the layout, coding parameters and quorum analysis.

**How could migration proceed?** Record an epoch, read the old placement, reconstruct into a new placement, verify durability, switch a durable mapping and retire old shards after old readers finish.

**What about concurrent deletes?** Migrate tombstones and fence writes against the current epoch. Otherwise a delayed copy can restore a deleted object.

---

## 9. Bugs worth discussing

```text
failure report ─► minimal failing case ─► guard ─► mutation or external client replay
```

The most dangerous bugs produced plausible answers. Reassigning a shard index left its CRC intact. Treating an unavailable disk as proof of deletion destroyed surviving pieces. A permissive test client also missed the SDK's signed chunk and trailer path.

**How was recovery loss reproduced?** Move three disk folders aside, restart, count the survivors, then return the original folders and compare the bytes. Recovery now preserves uncertain state.

**How was a split overwrite reproduced?** Block half the label renames, retain both sealed versions, restore writable labels and restart. The test checks the exact old filenames and the final payload.

**What did the SDK teach us?** The CLI's regular upload path passed while the SDK's signed streaming requests failed. Logging the payload mode identified the missing chain. The regression suite verifies an actual multipart ETag and downloads the entire result.

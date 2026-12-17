# How Stash works

This document follows **one file** on its trip from your laptop to the disk and back.
Every part of Stash is a stop on that trip. When new parts are built (erasure coding,
the cluster), they become new stops on the same trip, and this document grows.

*Status: what is on `main` today. Each node stores whole files on its own disk.*

---

## 1. The idea in one sentence

Stash is a program that **speaks the same HTTP language as Amazon S3**, so any S3 tool
(the AWS CLI, the AWS SDKs) can store and fetch files from it without knowing it is not Amazon.

## 2. The trip, at a glance

```
 your laptop                      Stash
┌──────────────┐   HTTP    ┌───────────┐   ┌─────────────────────────────── one node ───┐
│ aws s3 cp …  │ ────────► │  HAProxy  │ ─►│ Jetty ─► NodeHandler ─► Router             │
└──────────────┘           └───────────┘   │               │           │                │
                                           │               │     ObjectActions          │
                                           │               │     (checks the upload)    │
                                           │               │           │                │
                                           │               │     ErasureStore           │
                                           │               │  (codec: 6 pieces/block)   │
                                           │               │           │                │
                                           │               │  LocalStore × 6 ─► disk-0…5│
                                           │               │                            │
                                           │        ErrorHandler  ◄── any failure       │
                                           └────────────────────────────────────────────┘
```

Seven stops, plus one side door: if anything fails at any stop, the exception goes to ErrorHandler,
which decides the reply and the log line (section 6). The next section walks through the stops in order.

## 3. The upload trip: `aws s3 cp cat.txt s3://photos/`

### Stop 1: the AWS CLI turns your command into an HTTP request

The AWS CLI is just an HTTP client. It knows the S3 rules ("an upload is a `PUT` to
`/bucket/key`") and writes the request for you:

```
PUT /photos/cat.txt HTTP/1.1
Host: localhost:9000
Content-Type: text/plain
Content-Length: 6
Expect: 100-continue
x-amz-content-sha256: 5891b5b5…            SHA-256 of the body
x-amz-checksum-crc64nvme: akP7S61aVgc=     CRC64NVME of the body
Authorization: AWS4-HMAC-SHA256 Credential=x/…, Signature=…

<the 6 bytes of cat.txt>
```

(This is what CLI 2.34 sends over plain HTTP. Other clients and SDKs may wrap the body in
"aws-chunked" format and send the checksum *after* the body, as a trailer. Stash takes both.)

Normally it sends this to `s3.amazonaws.com`. Setting `AWS_ENDPOINT_URL=http://localhost:9000`
makes it send exactly the same request to Stash instead. That is the whole trick.

The `Authorization` line is a signature made with your access key. Stash ignores it for now,
which is why any fake key works. (Checking it is the SigV4 slice.)

### Stop 2: HAProxy picks a node

- **In:** the HTTP request, on port 9000.
- **Does:** chooses the healthy node with the fewest requests in progress and forwards the request
  to it unchanged. It checks every node's `/health` every 2 seconds and skips dead ones.
- **Out:** the same request, now arriving at one node (say node c).
- **File:** `deploy/haproxy.cfg` (configuration only; HAProxy is not our code).

### Stop 3: Jetty receives it

- **In:** raw bytes from the network.
- **Does:** Jetty is the web server library inside every node. It reads the HTTP request and
  starts a new lightweight (virtual) thread to handle it. Every request gets its own thread.
- **Out:** a Java `Request` object, handed to our code.
- **File:** `node/Node.java` sets Jetty up (port, threads, timeouts) once, when the node starts.
- **Before the first request:** when a node starts, it first cleans up what a crash may have left on
  its disk (recovery, section 4), and only then opens its port. So no request ever sees a half-done write.

### Stop 4: NodeHandler, the front door

- **In:** every request that reaches this node.
- **Does:** writes the first log line (`<-`), asks the Router what the request is, hands it to the
  right action, and writes the last log line (`->`). If anything fails, it passes the exception to
  `api/error/ErrorHandler.java` (see "When something fails" below).
- **Out:** the request plus "this is a PutObject".
- **File:** `api/NodeHandler.java`, method `handle()`.

### Stop 5: Router, "what is this request?"

- **In:** method `PUT`, path `/photos/cat.txt`, no query.
- **Does:** splits the path into **bucket** (`photos`) and **key** (`cat.txt`, the file's name),
  decodes `%20`-style codes, and picks the action from method + path shape.
- **Out:** `S3Request(action=PUT_OBJECT, bucket="photos", key="cat.txt")`.
- **File:** `api/routing/Router.java`.

| Request | Action | CLI command |
|---|---|---|
| `GET /` | ListBuckets | `aws s3 ls` |
| `PUT /photos` | CreateBucket | `aws s3 mb s3://photos` |
| `DELETE /photos` | DeleteBucket | `aws s3 rb s3://photos` |
| `GET /photos?list-type=2&…` | ListObjectsV2 | `aws s3 ls s3://photos/` |
| `PUT /photos/cat.txt` | PutObject | `aws s3 cp cat.txt s3://photos/` |
| `GET /photos/cat.txt` | GetObject | `aws s3 cp s3://photos/cat.txt .` |
| `HEAD /photos/cat.txt` | HeadObject | (sent by `cp` before a download) |
| `DELETE /photos/cat.txt` | DeleteObject | `aws s3 rm s3://photos/cat.txt` |

Anything else (multipart upload, ListObjects v1, …) is `UNKNOWN` and gets `501 NotImplemented`.
A path with a broken `%` code gets `400 InvalidURI`. The Router only looks at the *names* of query
parameters to pick the action; the action reads their values.

### Stop 6: ObjectActions, the HTTP side of the action

- **In:** the routed request.
- **Does:** checks the upload, then calls the store with plain values:
  `store.put("photos", "cat.txt", "text/plain", bytes)`. The checks come in two rounds.
- **Out:** sends `200 OK` with an `ETag` header (the file's MD5 fingerprint) back to the client.
- **Files:** `api/actions/ObjectActions.java` (and `BucketActions.java` for buckets), `api/upload/`.

**Round 1: the headers, before a single body byte is read** (`api/upload/UploadRequest.java`).
The CLI sent `Expect: 100-continue`, so it is waiting for a go-ahead before sending the body. A refusal
here reaches it while it waits: it never uploads 5 GB just to hear "no".

| Check | If it fails |
|---|---|
| a length is given (`Content-Length`, or `x-amz-decoded-content-length` for aws-chunked) | `411 MissingContentLength` |
| the size is at most 5 GiB (S3's limit for one PUT) | `400 EntityTooLarge` |
| `Content-MD5`, if sent, is 16 bytes of base64 | `400 InvalidDigest` |
| at most one `x-amz-checksum-*`, as a header or announced in `x-amz-trailer`, well formed | `400 InvalidRequest` |
| `x-amz-content-sha256` is `UNSIGNED-PAYLOAD`, `STREAMING-…` or a real SHA-256 | `400 InvalidArgument` |

**Round 2: the bytes, while they stream to the disk** (`api/upload/VerifyingInputStream.java`).
Every byte passes through a checker on its way to ErasureStore. It counts them and computes, in one pass,
every fingerprint the headers promised:

| Promise | If the bytes don't match |
|---|---|
| the length | `400 IncompleteBody` |
| `Content-MD5` | `400 BadDigest` |
| `x-amz-checksum-crc32` / `crc32c` / `crc64nvme` / `sha1` / `sha256` (header, or trailer after an aws-chunked body) | `400 BadDigest` |
| `x-amz-content-sha256` as a real hash | `400 XAmzContentSHA256Mismatch` |

The CLI sends a CRC64NVME and a SHA-256 with every upload, so every `aws s3 cp` is checked twice.
CRC64NVME is not in the JDK; `api/upload/Crc64Nvme.java` implements it.

**Why round 2 rides inside the stream:** the bytes arrive while ErasureStore writes them, so the verdict
can only come at the very end. The checker gives it just before "end of stream": on a mismatch, that read
throws instead of saying "done". ErasureStore then deletes the 6 new boxes and never touches the labels
(section 4). The old version stays.

If the body is aws-chunked (some SDKs send it), `api/body/AwsChunkedInputStream.java` unwraps it first and
keeps the trailer lines, so a checksum sent after the body is checked too.

### Stop 7: ErasureStore, splitting the file over 6 disks

- **In:** bucket, key, content type, a stream of bytes.
- **Does:** checks the names (bucket: 3 to 63 lowercase letters, digits, `.` and `-`, `400 InvalidBucketName`;
  key: at most 1024 bytes of UTF-8, `400 KeyTooLongError`), then cuts the stream into **1 MiB blocks**. The
  **codec** turns each block into 6 pieces: 4 data pieces (plain quarters of the block) and 2 parity pieces
  computed from them. Any 4 of the 6 give the block back. Piece *i* of every block is appended, after its own
  CRC32C checksum, to the shard file on **disk *i***.
- **Out:** the file's info (size, MD5 of the whole file).
- **Files:** `erasure/ErasureStore.java` (the plug), `erasure/ErasureCodec.java` (the math, with the Reed-Solomon
  code from Backblaze in `com/backblaze/erasure/`), and `storage/LocalStore.java` (one per disk: saves one shard
  file with the save rule below). None of them know anything about HTTP.

```
stream ─► 1 MiB block ─► codec ─► 6 pieces ─► [CRC][piece] appended to the shard file on disk-0 … disk-5
       ─► next block … until the stream ends
```

Memory per upload stays about 2.5 MiB (one block and its 6 pieces, reused), whatever the file size.

## 4. How a file sits on the disk

The node's data folder holds **6 disk folders**, standing in for 6 disks (and, from the cluster step on, for
6 nodes). A bucket is a folder on every disk. Each file gets its own small folder on every disk, holding two
things:

```
data/
├── disk-0/
│   └── photos/                      ← bucket "photos"
│       └── 887c91b7…/               ← one folder per file; the name is a hash of "cat.txt"
│           ├── meta                 ← the LABEL: what this file is, and which shard this disk holds
│           └── data-1734…-f1d40a32… ← the BOX: shard 0 of every block
├── disk-1/ … same, with shard 1
…
└── disk-5/ … same, with shard 5 (parity)
```

`meta` is a small text file, the same on every disk except `shardIndex`:

```
key=cat.txt
size=12
etag=78d2b05e9b1de272664f15f0d8159415
contentType=text/plain
lastModified=2026-12-09T14:45:07Z
dataFile=data-1734420000000-f1d40a32-…
shardIndex=2
dataShards=4
parityShards=2
blockSize=1048576
```

`dataFile=` is the link between the label and the box. Its name is the **version id** of the upload (time +
random), the same on all 6 disks, so a reader never mixes shards from two uploads. `dataShards`, `parityShards`
and `blockSize` record how the file was split, so it stays readable even if the defaults change later.

A shard file is the pieces of every block, one after another, each behind its checksum:

```
[CRC32C][piece of block 0] [CRC32C][piece of block 1] … [CRC32C][piece of the last block]
```

A full block gives pieces of 256 KiB. The last block is padded only to a multiple of 4 bytes, so a 10-byte file
takes 3 bytes per shard, not 256 KiB. In all, a file takes **1.5× its size** on disk (3× for plain copies).

**Why a CRC per piece?** Reed-Solomon can rebuild a piece that is **missing**, but it can't tell that a piece
is **wrong**. A disk can rot silently: one bit flips and the file still "exists". The CRC (a 4-byte
fingerprint) tells a reader which piece is bad; that piece is then treated as missing and rebuilt from the others.

**Why a hash for the folder name?** The key comes from the user and could be anything, even
`../../etc/passwd`. A hash turns any key into 64 safe characters, so a file can never land
outside its bucket.

**The rule for saving, on each disk:**
1. Write the bytes into a **new** box with the new version's name. Sync the box, then sync the folder.
2. Replace the label in one step (an atomic rename) so it points to the new box. Sync the folder.
3. Delete the old box.

Across the 6 disks: **step 1 runs on all 6 disks first**, and only then step 2 and 3 on each disk. Only after
all 6 does the node reply "saved". A failure during step 1 (client gone, a failed checksum) deletes the 6 new
boxes, and the old version is untouched.

On one disk, the file "changes" only at step 2, and that step cannot be half-done. So a reader of that disk
always gets the complete old version or the complete new one, and a crash can at worst leave an unused box
behind.

**The commit point.** Step 2, the rename, is the moment the upload counts on that disk. Before it, any
failure undoes the work (the new box is deleted) and the request fails; the old version is untouched. After
it, the upload has succeeded there: if step 3 fails, that box is only a leftover, logged as a WARN, and
recovery removes it at the next start. A delete works the same way: once the label is gone and synced, the
object is gone from that disk, whatever happens to its box. One case sits right on the line: the rename worked
but syncing the folder failed. The new label may already be live, so its box is kept, and the reply is still
500, because we can't promise it survives a crash. On a 500 the client retries; PUT and DELETE are safe to
repeat (S3 has the same rule).

**A crash between disks.** The 6 label switches happen one disk after another, so a crash can leave, say,
3 disks on the new version and 3 on the old. Recovery fixes that at the next start: the new version's boxes
were synced on **all 6** disks before any label moved, so it **rolls the new version forward** on the
disks that are behind. A delete that crashed halfway (fewer than 4 disks still hold the file) is finished,
since the file could never be read again anyway.

**Two uploads of the same key at once.** Each writes its own boxes (version names never clash), outside any
lock. Only the short step "switch the 6 labels, delete the old boxes" is locked per key, and readers take the
same lock for the moment they read the labels and open the boxes. So a reader never sees 3 disks switched and
3 not. The last upload to switch the labels wins, as in S3.

**Why sync the folder too?** The OS changes files and folders in RAM first and writes them to the disk
later, in any order. Syncing a file saves its bytes; syncing its folder saves the folder's list of names
(created, renamed, deleted). Without the folder sync, a power cut after "saved" could undo the rename
but keep the delete, leaving a label that points to a box that is gone. With it, the disk always has
either the old label and old box, or the new label and new box. Deletes and new buckets are synced the
same way before the reply.

**Recovery at startup.** Before a node opens its port, it settles crashes between disks (above), recreates
bucket folders on a disk that was replaced, then lets each disk remove what a crash can leave behind:
half-written labels (`meta.tmp-…`), boxes no label points to, and empty object folders. It never touches a
box a label points to, and leaves a folder alone if its label can't be read. It logs:

```
recovery disk-0: removed 1 tmp labels, 2 orphan data files, 1 empty folders; kept 0 unreadable labels
…
recovery: rolled 0 labels forward, removed 0 unreadable objects
```

## 5. The download trip: `aws s3 cp s3://photos/cat.txt -`

Same stops, opposite direction for the bytes:

1. **AWS CLI** sends `HEAD /photos/cat.txt` first (to learn the size), then `GET /photos/cat.txt`.
2. **HAProxy** forwards each to a node.
3. **Jetty, NodeHandler, Router** route it: HeadObject, then GetObject.
4. **ErasureStore** reads the 6 labels and picks the version that **at least 4** agree on. Then, block by block:
   - read the 4 data pieces and check each one's CRC;
   - all good: join them, no math (the normal case; parity is never read);
   - one missing or bad: read a parity piece instead, and the codec rebuilds the block. The bad piece is
     logged: `bad block 1 in shard 2 of photos/cat.txt (CRC mismatch): treating it as missing`.
5. **ObjectActions** sends the label's info as headers (`Content-Length`, `ETag`, …) and streams the
   rebuilt bytes back.

**What it survives.** Any 2 lost or damaged pieces per block: 2 deleted disk folders, or 1 deleted folder plus
a rotten byte somewhere else. The client gets the exact bytes and never knows. Phase E (healing) will also
write the repaired piece back.

**A broken file is never served as fine.** If fewer than 4 good pieces are left for a block:
- in the first block: nothing has been sent yet, so the reply is a 500 (`NotEnoughShardsException`);
- in a later block: the reply has started, so the connection is cut and the client sees a failed download,
  never a short one that looks complete, and never wrong bytes.

If the client hangs up halfway through a download, that is "client gone" (section 6): one INFO line, the
open shard files are closed, nothing else to do.

## 5b. The listing trip (`aws s3 ls`, `aws s3 ls s3://photos/`)

`aws s3 ls` with no bucket is `GET /`: ErasureStore lists the bucket folders of every disk (skipping any folder whose name
is not a valid bucket name) and BucketActions writes the `ListAllMyBucketsResult` XML.

Listing what is inside a bucket is also one request, and the bucket name is in the path:

```
GET /photos?list-type=2&prefix=&delimiter=%2F&encoding-type=url
  Router          ListObjectsV2, bucket=photos
  BucketActions   reads prefix, delimiter, page size, continuation token
  ErasureStore    opens every meta file in photos/ on every disk, keeps a key if at least 4 disks agree on
                  one version of it and it starts with the prefix, sorted
  ListPage        groups "cats/tom.jpg" and "cats/kit.jpg" into one folder "cats/", cuts a page of at most 1000
  BucketActions   writes the XML reply
```

- **Folders are fake.** S3 stores flat keys. With `delimiter=/`, every key with a `/` after the prefix collapses into a
  "common prefix", and the CLI prints it as `PRE cats/`.
- **Why every label is opened.** Folder names on disk are hashes, so the key is only inside `meta`. Listing cost grows with
  the bucket. Fine for this project.
- **Pages.** If more than `max-keys` entries match, the reply says `IsTruncated=true` and gives a `NextContinuationToken`
  (the last entry, base64). The CLI sends it back and gets the next page. `aws s3 rm --recursive` relies on this.
- **`encoding-type=url`.** The CLI asks for keys percent-encoded so odd characters survive the XML. A `+` must go out as
  `%2B`, because the CLI turns `+` into a space.
- **`--recursive`** drops the delimiter, so every key is listed and nothing is grouped. `--page-size` sets `max-keys`.
- **A broken label** (a `meta` that can't be read) is skipped with a WARN line, so one bad object can't hide the rest.

## 6. When something fails

Every failure is one of three kinds, and each has its own reply and log line:

| Kind | Example | Reply | Log |
|---|---|---|---|
| client mistake | wrong checksum, no such key | 4xx S3 error | one INFO line |
| client gone | phone lost Wi-Fi mid-upload | none, the connection is closed | `client went away`, INFO, no stack trace |
| our fault | disk error, corrupt object, bug | 500 `InternalError`, or a cut connection if the reply had started | ERROR with stack trace |

All three are decided in one place, `api/error/ErrorHandler.java`. Actions and the store only throw.

**Where a `catch` is allowed.** Outside ErrorHandler, a `catch` may do only one of two jobs:

- **undo**: remove what this code just created (the new box, a half-written label, an open file). Only the
  code that made `data-5c1d…` knows its name; by the time an exception reaches ErrorHandler, that is lost.
- **give the error a meaning**: turn a low-level error into what it means here. "Reading the client's body
  failed" means *client gone* (`api/body/ClientStreams.java`); "the folder already exists" means
  `BucketAlreadyOwnedByYou`; "the box ended early" means *corrupt object*; "the label file is missing"
  means *no such key*. Deciding that the request still succeeds is a meaning too: a broken label skipped in
  a listing, a leftover after the commit point.

Anything else, including logging a failure or answering one, belongs to ErrorHandler. Exception classes live
in one folder per layer: `api/error/` for the HTTP side and `storage/error/` for the disk side (storage
never depends on the HTTP side).

"Client gone" is told apart from "disk broke" by where the failure happens: only the streams that face the
client are wrapped, so a failed read of the request or a failed write of the reply is labelled "client gone",
and a disk error never is. The connection is then aborted without an error page, even if the client still
listens.

For what "undo" means for an upload or a delete, see the commit point in section 4.

When undoing fails too, the first error is kept and the cleanup error is attached to it ("Suppressed:" in
the stack trace), so the log always shows what really went wrong. If the first error is a quiet one (client
mistake or client gone), ErrorHandler logs the attached cleanup error at ERROR on its own line: a disk problem
never hides behind an INFO line.

A `HEAD` reply has no body, so for HEAD only the status code carries the error.

## 7. Watch it happen

Run one node (stop the Docker cluster first; both use port 9000):

```bash
mvn -q package -DskipTests && java -jar target/stash.jar config/node.yaml
```

In a second terminal:

```bash
export AWS_ACCESS_KEY_ID=x AWS_SECRET_ACCESS_KEY=x AWS_DEFAULT_REGION=us-east-1 AWS_ENDPOINT_URL=http://localhost:9000
aws s3 mb s3://photos
aws s3 cp cat.txt s3://photos/cat.txt
aws s3 cp cat.txt s3://photos/cat.txt      # again: an overwrite
aws s3 cp s3://photos/cat.txt -
aws s3 rm s3://photos/cat.txt
```

Then try the failure cases:

```bash
aws s3api put-object --bucket photos --key cat.txt --body cat.txt --checksum-crc32 AAAAAA==   # wrong checksum
aws s3 cp s3://nope/x -                                                                        # no such bucket
```

The node prints one block per request. `<-` is a request arriving, `->` is the answer leaving,
and the indented lines are the stops in between. Real log lines from two runs (timestamps and
thread names trimmed):

```
recovery: removed 0 tmp labels, 0 orphan data files, 0 empty folders; kept 0 unreadable labels
                                                            ← at startup, before the port opens
<- PUT /photos                                              create the bucket
   routed: CreateBucket  bucket=photos  key=null
   created folder photos/
-> 200 (2 ms)

<- PUT /photos/cat.txt                                      first upload
   routed: PutObject  bucket=photos  key=cat.txt
   wrote   photos/887c91b7…/data-b4721448…  (12 bytes, md5 78d2b05e…)     ← new box
   label   photos/887c91b7…/meta  now points to data-b4721448…            ← label switched
-> 200 (19 ms)

<- PUT /photos/cat.txt                                      overwrite
   routed: PutObject  bucket=photos  key=cat.txt
   wrote   photos/887c91b7…/data-f1d40a32…  (12 bytes, md5 78d2b05e…)     ← another new box
   label   photos/887c91b7…/meta  now points to data-f1d40a32…
   removed old version data-b4721448…                                    ← old box gone
-> 200 (7 ms)

<- PUT /photos/cat.txt                                      wrong checksum
   routed: PutObject  bucket=photos  key=cat.txt
   refused: BadDigest (The CRC32 you specified did not match the calculated checksum.)
-> 400 (8 ms)                                               ← no "label" line: the old version stays

<- GET /                                                    aws s3 ls
   routed: ListBuckets  bucket=null  key=null
   found   1 buckets
-> 200 (2 ms)

<- GET /photos?list-type=2&prefix=&delimiter=%2F&encoding-type=url        aws s3 ls s3://photos/
   routed: ListObjectsV2  bucket=photos  key=null
   read    1 labels in photos/  (1 match prefix "")
   listed  1 objects, 0 folders
-> 200 (3 ms)

<- HEAD /photos/cat.txt                                     download, step 1: size
   routed: HeadObject  bucket=photos  key=cat.txt
   label   photos/887c91b7…/meta  read (12 bytes, md5 78d2b05e…)
-> 200 (1 ms)

<- GET /photos/cat.txt                                      download, step 2: bytes
   routed: GetObject  bucket=photos  key=cat.txt
   label   photos/887c91b7…/meta  points to data-f1d40a32…, reading it (12 bytes)
-> 200 (1 ms)

<- GET /nope/x                                              no such bucket
   routed: GetObject  bucket=nope  key=x
   refused: The specified bucket does not exist: nope
-> 404 (0 ms)

<- PUT /photos/cat.txt                                      the client hung up mid-upload
   routed: PutObject  bucket=photos  key=cat.txt
   client went away: Early EOF                              ← its half-written box is already deleted
-> client went away (313 ms)

<- DELETE /photos/cat.txt                                   delete
   routed: DeleteObject  bucket=photos  key=cat.txt
   removed photos/887c91b7…/meta and data-f1d40a32…
-> 204 (1 ms)
```

Look at the files while you go: `ls -R data/a/photos` and `cat data/a/photos/*/meta`.

To see the raw HTTP the CLI sends, add `--debug` to any `aws` command.

## 8. Where each part lives

```
src/main/java/dev/stash/
├── Main.java                  starts one node from a yaml file
├── config/                    reads the yaml (node id, port, data folder, timeouts)
├── node/Node.java             builds Jetty and the store, starts listening
├── api/                       the HTTP side (never touches the disk directly)
│   ├── NodeHandler.java           stop 4: front door
│   ├── routing/                   stop 5: Router, S3Request, Action
│   ├── actions/                   stop 6: BucketActions, ObjectActions, ListPage
│   ├── xml/Xml.java               escapes text for XML replies
│   ├── body/                      AwsChunkedInputStream unwraps aws-chunked; ClientStreams marks client hang-ups
│   ├── upload/                    stop 6 checks: UploadRequest (headers), VerifyingInputStream (bytes),
│   │                                  ChecksumAlgorithm, Crc64Nvme
│   └── error/                     ErrorHandler (every failure → reply + log), S3Error (XML), the api exceptions
├── erasure/                   stop 7: the file over 6 disks (never sees HTTP)
│   ├── ErasureStore.java          blocks → codec → 6 shard files with a CRC per piece; reads, rebuilds, recovery
│   ├── ErasureCodec.java          1 block ↔ 4 data + 2 parity pieces (Reed-Solomon)
│   └── error/                     NotEnoughShardsException (fewer than 4 good pieces)
└── storage/                   one disk folder (never sees HTTP)
    ├── LocalStore.java            folders, labels, boxes; the save rule on one disk
    ├── ObjectMeta.java            the label's fields
    ├── BucketName.java            bucket name rules
    ├── ObjectKey.java             key rules (at most 1024 bytes)
    └── error/                     StorageException ("no such bucket", …), CorruptObjectException, CorruptLabelException

deploy/
├── docker-compose.yml         6 nodes + HAProxy
├── haproxy.cfg                stop 2
└── config/node-a…f.yaml       one settings file per node
```

## 9. What is not there yet, and where it will go

| Missing | What you see today | Where it will fit in the trip |
|---|---|---|
| Signature check (SigV4) | any key is accepted | a new check at stop 4, before routing |
| Cluster | each node splits files over its own 6 disk folders, so through HAProxy a download can land on a node that does not have the file | stop 7: the 6 disk folders become 6 nodes (day 2) |
| Multipart upload | `aws s3 cp` fails for files over 8 MB (the CLI switches to multipart, which gets 501) | new actions at stop 6 |
| Repeated headers (A2a-fix) | a header sent twice: only the first value is checked | round 1 at stop 6 |
| Bucket race (A2-race) | a first upload racing DeleteBucket can bring the deleted bucket back | stop 7 |
| Server limits (A2c) | no cap on header size, slow clients or requests at once | stop 3 (Jetty settings) |
| Safe, traceable logs (A2d) | a key with a line break can fake a log line; no request id | stop 4 and ErrorHandler |
| Healing | a bad piece is rebuilt for each read but stays bad on disk | phase E: write the rebuilt piece back |

## 10. Words used in this document

- **Bucket**: a named container for files. On disk, a folder.
- **Key**: a file's full name inside a bucket, for example `2024/cat.txt`.
- **Object**: one stored file: its key, its bytes and its info.
- **Label (`meta`)**: the small file describing an object and pointing to its bytes.
- **Box (`data-…`)**: the file holding an object's bytes.
- **ETag**: an MD5 fingerprint of the bytes. Clients use it to check nothing was corrupted.
- **Action**: one kind of S3 operation, such as PutObject.
- **Node**: one running copy of Stash. The cluster runs six.
- **Checksum**: a fingerprint of the bytes sent with an upload (CRC32, CRC64NVME, SHA-256, …), so the
  server can tell if any byte changed on the way.
- **aws-chunked**: a body format some SDKs use: the bytes in chunks, with optional checksums after the end.
- **`Expect: 100-continue`**: "tell me if you'll take this before I send the body."
- **Commit point**: the moment a change counts (for an upload, the label rename).
- **Recovery**: the clean-up a node runs at startup, removing what a crash left behind.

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
└──────────────┘           └───────────┘   │                           │                │
                                           │                     ObjectActions          │
                                           │                           │                │
                                           │                      LocalStore ─► disk    │
                                           └────────────────────────────────────────────┘
```

Seven stops. The next section walks through them in order.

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

### Stop 4: NodeHandler, the front door

- **In:** every request that reaches this node.
- **Does:** writes the first log line (`<-`), asks the Router what the request is, hands it to the
  right action, and writes the last log line (`->`). If anything fails, it sorts the failure into one
  of three kinds (see "When something fails" below).
- **Out:** the request plus "this is a PutObject".
- **File:** `api/NodeHandler.java`, method `handle()`.

### Stop 5: Router, "what is this request?"

- **In:** method `PUT`, path `/photos/cat.txt`, no query.
- **Does:** splits the path into **bucket** (`photos`) and **key** (`cat.txt`, the file's name),
  decodes `%20`-style codes, and picks the action from method + path shape.
- **Out:** `S3Request(action=PUT_OBJECT, bucket="photos", key="cat.txt")`.
- **File:** `api/routing/Router.java`.

| Request | Action |
|---|---|
| `PUT /photos` | CreateBucket |
| `DELETE /photos` | DeleteBucket |
| `PUT /photos/cat.txt` | PutObject |
| `GET /photos/cat.txt` | GetObject |
| `HEAD /photos/cat.txt` | HeadObject |
| `DELETE /photos/cat.txt` | DeleteObject |

### Stop 6: ObjectActions, the HTTP side of the action

- **In:** the routed request.
- **Does:** reads what HTTP provides (the `Content-Type`, the body). Before reading a single body
  byte, it checks the headers (`api/upload/UploadRequest.java`): is there a length, is it at most
  5 GiB, are `Content-MD5` and `x-amz-checksum-*` well formed? A refusal here reaches the client
  while it is still waiting for "100 Continue", so it never sends the body.
  Then it wraps the body: unwrap aws-chunked if needed, and pass every byte through
  `api/upload/VerifyingInputStream.java`, which counts them and computes the fingerprints the
  headers promised. Then it calls the store with plain values:
  `store.put("photos", "cat.txt", "text/plain", bytes)`.
- **Why the byte check rides inside the stream:** the bytes arrive while LocalStore writes them, so
  the verdict can only come at the end. The verifier gives it just before "end of stream": on a
  mismatch, the read throws instead, LocalStore deletes the new data file and never touches the
  label. The old version stays, and the client gets `BadDigest` / `IncompleteBody`.
- **Out:** sends `200 OK` with an `ETag` header (the file's MD5 fingerprint) back to the client.
- **File:** `api/actions/ObjectActions.java` (and `BucketActions.java` for buckets).

### Stop 7: LocalStore, the disk

- **In:** bucket, key, content type, a stream of bytes.
- **Does:** saves the file in two steps, described in the next section.
- **Out:** the file's info (size, MD5).
- **File:** `storage/LocalStore.java`. It knows nothing about HTTP.

## 4. How a file sits on the disk

A bucket is a folder. Each file gets its own small folder, holding two things:

```
data/
└── photos/                      ← bucket "photos"
    └── 887c91b7…/               ← one folder per file; the name is a hash of "cat.txt"
        ├── meta                 ← the LABEL: what this file is
        └── data-f1d40a32…       ← the BOX: the actual bytes
```

`meta` is a small text file:

```
key=cat.txt
size=12
etag=78d2b05e9b1de272664f15f0d8159415
contentType=text/plain
lastModified=2026-12-09T14:45:07Z
dataFile=data-f1d40a32-…
```

The last line, `dataFile=`, is the link between the label and the box.

**Why a hash for the folder name?** The key comes from the user and could be anything, even
`../../etc/passwd`. A hash turns any key into 64 safe characters, so a file can never land
outside its bucket.

**The rule for saving:**
1. Write the bytes into a **new** box with a random name. Sync the box, then sync the folder.
2. Replace the label in one step (an atomic rename) so it points to the new box. Sync the folder.
3. Delete the old box.
4. Only now reply "saved".

The file "changes" only at step 2, and that step cannot be half-done. So a reader always gets
the complete old version or the complete new one, and a crash can at worst leave an unused box behind.

**Why sync the folder too?** The OS changes files and folders in RAM first and writes them to the disk
later, in any order. Syncing a file saves its bytes; syncing its folder saves the folder's list of names
(created, renamed, deleted). Without the folder sync, a power cut after "saved" could undo the rename
but keep the delete, leaving a label that points to a box that is gone. With it, the disk always has
either the old label and old box, or the new label and new box. Deletes and new buckets are synced the
same way before the reply.

**Recovery at startup.** Before a node opens its port, it walks its data folder and removes what a crash
can leave behind: half-written labels (`meta.tmp-…`), boxes no label points to, and empty object folders.
It never touches a box a label points to, and leaves a folder alone if its label can't be read. It logs:

```
recovery: removed 1 tmp labels, 2 orphan data files, 1 empty folders; kept 0 unreadable labels
```

**When something fails.** Every failure is one of three kinds, and each has its own reply and log line:

| Kind | Example | Reply | Log |
|---|---|---|---|
| client mistake | wrong checksum, no such key | 4xx S3 error | one INFO line |
| client gone | phone lost Wi-Fi mid-upload | none, the connection is closed | `client went away`, INFO, no stack trace |
| our fault | disk error, corrupt object, bug | 500 `InternalError`, or a cut connection if the reply had started | ERROR with stack trace |

"Client gone" is told apart from "disk broke" by where the failure happens: only the streams that face the
client are wrapped (`api/body/ClientGoneException.java`), so a failed read of the request or a failed write
of the reply is labelled "client gone", and a disk error never is.

An upload has a **commit point**: the moment the label is renamed. Before it, any failure undoes the work
(the new box is deleted) and the request fails. After it, the upload has succeeded: if deleting the old
box fails, that is only a leftover, logged as a WARN, and recovery removes it at the next start. Deletes
work the same way once the label is gone. One case sits right on the line: the rename worked but syncing the
folder failed. Then the new label may already be live, so its box is kept, and the reply is still 500,
because we can't promise it survives a crash. On a 500 the client retries, and PUT and DELETE are safe
to repeat (S3 has the same rule).

When undoing fails too, the first error is kept and the cleanup error is attached to it ("Suppressed:" in
the stack trace), so the log always shows what really went wrong.

## 5. The download trip: `aws s3 cp s3://photos/cat.txt -`

Same stops, opposite direction for the bytes:

1. **AWS CLI** sends `HEAD /photos/cat.txt` first (to learn the size), then `GET /photos/cat.txt`.
2. **HAProxy** forwards each to a node.
3. **Jetty, NodeHandler, Router** route it: HeadObject, then GetObject.
4. **LocalStore** reads the label, follows `dataFile=` to the box, and opens it.
5. **ObjectActions** sends the label's info as headers (`Content-Length`, `ETag`, …) and streams
   the box's bytes back.

**A broken box is never served as fine.** Before sending anything, LocalStore checks that the open box has
exactly the size the label says. If not, the object is corrupt: 500 and an ERROR line saying
`corrupt object` (phase E will repair it). If the box still ends early while sending, the reply is not
finished normally: the connection is cut, so the client sees a failed download, never a short one that
looks complete.

## 5b. The listing trip (`aws s3 ls s3://photos/`)

Same front half, different end. It is one request, and the bucket name is in the path:

```
GET /photos?list-type=2&prefix=&delimiter=%2F&encoding-type=url
  Router          ListObjectsV2, bucket=photos
  BucketActions   reads prefix, delimiter, page size, continuation token
  LocalStore      opens every meta file in photos/ and keeps the keys that start with the prefix, sorted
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

## 6. Watch it happen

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

The node prints one block per request. `<-` is a request arriving, `->` is the answer leaving,
and the indented lines are the stops in between. A real run:

```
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

<- HEAD /photos/cat.txt                                     download, step 1: size
   routed: HeadObject  bucket=photos  key=cat.txt
   label   photos/887c91b7…/meta  read (12 bytes, md5 78d2b05e…)
-> 200 (1 ms)

<- GET /photos/cat.txt                                      download, step 2: bytes
   routed: GetObject  bucket=photos  key=cat.txt
   label   photos/887c91b7…/meta  points to data-f1d40a32…, reading it (12 bytes)
-> 200 (1 ms)

<- DELETE /photos/cat.txt                                   delete
   routed: DeleteObject  bucket=photos  key=cat.txt
   removed photos/887c91b7…/meta and data-f1d40a32…
-> 204 (1 ms)
```

Look at the files while you go: `ls -R data/a/photos` and `cat data/a/photos/*/meta`.

To see the raw HTTP the CLI sends, add `--debug` to any `aws` command.

## 7. Where each part lives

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
│   ├── body/                      unwraps aws-chunked uploads; ClientGoneException marks client hang-ups
│   ├── upload/                    upload checks: headers first, then bytes as they stream
│   └── error/                     S3Error builds XML errors; S3Exception = "fail with this error"
└── storage/                   the disk side (never sees HTTP)
    ├── LocalStore.java            stop 7: folders, labels, boxes
    ├── ObjectMeta.java            the label's fields
    ├── BucketName.java            bucket name rules
    ├── ObjectKey.java             key rules (at most 1024 bytes)
    ├── StorageException.java      "no such bucket", "no such key", …
    └── CorruptObjectException.java  a box that doesn't match its label (a server fault)

deploy/
├── docker-compose.yml         6 nodes + HAProxy
├── haproxy.cfg                stop 2
└── config/node-a…f.yaml       one settings file per node
```

## 8. What is not there yet, and where it will go

| Missing | What you see today | Where it will fit in the trip |
|---|---|---|
| Signature check (SigV4) | any key is accepted | a new check at stop 4, before routing |
| Erasure coding + cluster | each node keeps whole files on its own disk, so through HAProxy a download can land on a node that does not have the file | a new stop between 6 and 7: split the file into 6 pieces and send one piece to each node's LocalStore |
| Multipart upload | `aws s3 cp` fails for files over 8 MB | new actions at stop 6 |

## 9. Words used in this document

- **Bucket**: a named container for files. On disk, a folder.
- **Key**: a file's full name inside a bucket, for example `2024/cat.txt`.
- **Object**: one stored file: its key, its bytes and its info.
- **Label (`meta`)**: the small file describing an object and pointing to its bytes.
- **Box (`data-…`)**: the file holding an object's bytes.
- **ETag**: an MD5 fingerprint of the bytes. Clients use it to check nothing was corrupted.
- **Action**: one kind of S3 operation, such as PutObject.
- **Node**: one running copy of Stash. The cluster runs six.

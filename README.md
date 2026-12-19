# Stash

Stash is a Java 25 object store with a path-style S3 API. It splits each MiB into four data pieces and computes two Reed–Solomon parity pieces. With all six pieces stored, **any four can reconstruct the block**. Each piece has a CRC32C checksum. A bad piece triggers reconstruction and a background repair.

```text
       AWS CLI v2  ·  AWS SDK for Java v2  ·  Warp
                          │ SigV4
                   HAProxy :9000
                          │ least connections
              any Jetty node coordinates
               ┌────┬────┬┴───┬────┬────┐
               a    b    c    d    e    f
               D0   D1   D2   D3   P0   P1   ← placement rotates per key
               │    │    │    │    │    │
             six independent Docker volumes
```

## Run locally

Use a fresh shell with Docker Compose, OpenSSL and AWS CLI v2. These temporary credentials are local to this demo. Keep the shell open. The first Docker build downloads the Java dependencies.

```sh
export AWS_ACCESS_KEY_ID=$(openssl rand -hex 10)
export AWS_SECRET_ACCESS_KEY=$(openssl rand -hex 24)
export STASH_INTERNAL_SECRET=$(openssl rand -hex 32)
export AWS_DEFAULT_REGION=us-east-1 AWS_ENDPOINT_URL=http://localhost:9000
export COMPOSE_PROJECT_NAME=stashdemo COMPOSE_FILE=deploy/docker-compose.yml
bash scripts/smoke.sh
aws s3 mb s3://photos
aws s3 cp README.md s3://photos/example
aws s3 cp s3://photos/example - | cmp README.md -
aws s3 ls s3://photos/
```

The [smoke script](scripts/smoke.sh) runs `docker compose -f deploy/docker-compose.yml up --build -d`, waits for health and compares a random upload with its download. Check [HAProxy](http://localhost:8404/) or [node metrics](http://localhost:9000/metrics). Run `docker compose down` to remove the containers. Add `-v` only to discard all data in this demo project.

## Supported S3 operations

|Area|Operations|
|---|---|
|Buckets|CreateBucket, HeadBucket, ListBuckets, DeleteBucket|
|Objects|PutObject, HeadObject, GetObject including a single byte range, DeleteObject, ListObjectsV2|
|Multipart|CreateMultipartUpload, UploadPart, ListParts, CompleteMultipartUpload, AbortMultipartUpload|

See the [client compatibility matrix](results/compat.md) for tested cases. Use a single configured credential pair on a trusted network. The service does not implement IAM, encryption, presigned URLs, the versioning API, lifecycle rules, cross-region replication or dynamic membership.

## Measurements

Three [post-fix chaos runs](results/chaos.md) on Docker Desktop for macOS, Apple M2, checked every live key by SHA-256 and every deletion by GET. An earlier [failed run](results/raw/chaos-461.log) exposed seven incorrect reads across two keys. The fix binds each shard call to its intended node.

|Acknowledged keys|Live hashes|Deletes|Lost|Wrong reads|Failed delete checks|Flipped shards restored|
|---:|---:|---:|---:|---:|---:|---:|
|30,000|29,781|219|0|0|0|1,794|

The [Linux recovery journal](results/raw/linux-50434952131/rebuild.log) records three independent 10 GB node rebuilds at `3161292`. Each trial replaced one volume and checked the SHA-256 inventory of every rebuilt shard against the original.

|Linux recovery on Intel Xeon Platinum 8370C|Minimum|Median|Maximum|
|---|---:|---:|---:|
|Seconds including verification|78.02635941200015|81.67858000399997|83.50955415299995|
|Object MB/s restored|119.74677749660535|122.43111963393928|128.16181704950904|

## Failure boundaries

* A write needs five durable publications. With two nodes down, writes return 503. A read requires four matching labels and four good pieces per block. If one node missed the write, wait for catch-up before relying on tolerance of any two further losses.
* Concurrent writes through different coordinators use version order. They are not linearizable. A disconnected client may observe that an upload committed. A coordinator crash during a split label switch can leave an overwrite unavailable.
* A single HAProxy is a point of failure. Running all volumes on one host also leaves them exposed to the same host failure.
* Bucket listings materialize labels in memory. Small files pay for separate labels, shard files and filesystem allocation on each node.

## Reproduce

With Java 25 and Maven, run `mvn -B -ntp verify` and `python3 scripts/mutations.py`. See the [mutation output](results/raw/mutations.log). For client checks use `bash scripts/compat.sh` and `mvn -B -ntp -f verification/pom.xml test` against the running demo.

For destructive fault and measurement runs use a dedicated Docker host with the three demo credential variables exported and ports 9000 and 8404 free. The scripts recreate disposable projects and delete their volumes. For the three fault runs, use `RUN_LABEL=-bound bash scripts/chaos.sh 461 523 601` followed by `python3 scripts/chaos-report.py` in a clean results directory. To preserve the committed logs, pick another label and set the same `RUN_LABEL` for the report.

The [Linux rebuild workflow](.github/workflows/rebuild.yml) uses the commands below in Bash.

```bash
export STASH_OVERRIDE=deploy/rebuild.yml
source scripts/bench-env.sh stash
mkdir -p target
python3 -u scripts/disk-bench.py stash heal
```

[Request walkthrough](docs/how-stash-works.md) · [Design and failure model](docs/hld.md) · [Interview notes](docs/interview.md)

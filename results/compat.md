# S3 compatibility on Docker Desktop for macOS

On 18 December 2026 the AWS CLI ran against commit `0f1f82d` and the Java SDK against `46ad9ac`. Both used HAProxy and six Docker nodes on an Apple M2 with 8 cores, 16 GiB RAM, SSD, macOS 27.0.1, Docker 29.2.0 and Temurin 25.0.5.1. See [CLI](raw/cli.log) and [SDK](raw/sdk.log) for the exact environment, versions and output. The [initial SDK failure](raw/sdk-initial.log) exposed missing signed trailer support. The rerun used the SDK defaults.

|Operation|Java SDK v2|AWS CLI v2|Evidence|
|---|---|---|---|
|CreateBucket, HeadBucket, ListBuckets, DeleteBucket|Pass|Pass|Temporary buckets|
|PutObject, HeadObject, GetObject, DeleteObject|Pass|Pass|Byte comparisons and metadata|
|ListObjectsV2|Pass|Pass|Prefix and recursive listing|
|GetObject range|Pass|Pass|Across the 1 MiB boundary|
|CreateMultipartUpload, UploadPart, CompleteMultipartUpload|Pass|Pass|100 MiB. CLI uses automatic multipart|
|ListParts, AbortMultipartUpload|Pass|Untested|Explicit SDK calls|
|Missing bucket and key, invalid range|Pass|Untested|SDK status assertions|
|Empty, 1 byte, 1 MiB, 1 MiB + 1, Unicode, 1024-byte key|Pass|Untested|Parameterized SDK round trips|

From the repository root with the cluster running and the credentials exported, the commands were

```sh
export COMPOSE_PROJECT_NAME=stashproof AWS_ENDPOINT_URL=http://localhost:9000 AWS_DEFAULT_REGION=us-east-1 AWS_MAX_ATTEMPTS=1
(bash scripts/host.sh && bash scripts/compat.sh) >results/raw/cli.log 2>&1
(bash scripts/host.sh && JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home mvn -B -ntp -f verification/pom.xml test) >results/raw/sdk.log 2>&1
```

The initial SDK command used the same Maven invocation at the revision in its log. The original sdk.log was renamed sdk-initial.log before rerunning. The suite checks the final multipart ETag against the MD5 of the ordered binary part digests.

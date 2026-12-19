# Fault injection on Docker Desktop for macOS

The three uninterrupted seeds used an Apple M2 with 8 cores, 16 GiB RAM and SSD, macOS 27.0.1, Docker 29.2.0 and Temurin 25.0.5.1. Each log begins with the machine inventory. The six Docker nodes share one VM. Node F uses a bounded tmpfs to isolate the disk-full fault.

|Seed|Unique keys acknowledged|Live hashes checked|Deletes checked|Lost|Wrong reads|Delete check failures|Flips|Shard files sampled|Repair counters|CRC detections|Seconds|
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
|461|10000|9927|73|0|0|0|598|59896|2711|1004|271.92677933280356|
|523|10000|9927|73|0|0|0|600|60000|1932|989|272.748379125027|
|601|10000|9927|73|0|0|0|596|59682|3138|1006|314.0593288750388|
|Total|30000|29781|219|0|0|0|1794|179578|7781|2999|—|

- [Seed 461](raw/chaos-461-bound.log) ran at `86b8edf879b6` on Sat Dec 19 03:15:01 UTC 2026. It recorded 2 kills, 2 restarts, 1 pause, 774 writes during ENOSPC and these client errors — `{'GET RemoteDisconnected': 3, 'PUT RemoteDisconnected': 17, 'PUT 503': 422, 'DELETE RemoteDisconnected': 1}`.
- [Seed 523](raw/chaos-523-bound.log) ran at `6061a2684f15` on Sat Dec 19 03:20:08 UTC 2026. It recorded 2 kills, 2 restarts, 1 pause, 474 writes during ENOSPC and these client errors — `{'PUT RemoteDisconnected': 19, 'PUT 503': 506, 'DELETE RemoteDisconnected': 1, 'GET RemoteDisconnected': 1}`.
- [Seed 601](raw/chaos-601-bound.log) ran at `5f70c38d16f5` on Sat Dec 19 03:25:17 UTC 2026. It recorded 2 kills, 2 restarts, 1 pause, 102 writes during ENOSPC and these client errors — `{'PUT RemoteDisconnected': 17, 'GET RemoteDisconnected': 3, 'PUT 503': 433, 'GET 503': 1, 'DELETE RemoteDisconnected': 1}`.

Across these journals the client saw `{'GET RemoteDisconnected': 7, 'PUT RemoteDisconnected': 53, 'PUT 503': 1361, 'DELETE RemoteDisconnected': 3, 'GET 503': 1}`. A retry does not erase the original error. Counters come from final minus initial process metrics. Restarts reset counters and more than one read may detect the same bad piece. The number of flipped shards restored is independently checked against the original on-disk SHA-256 values.

## Method

Run only in a disposable test project. Export the credentials as in the README. The runner destroys and recreates only the stashfault project between seeds.

```sh
RUN_LABEL=-bound bash scripts/chaos.sh 461 523 601
python3 scripts/chaos-report.py
```

The seed selects fault targets, delays and shard offsets. Wall-clock scheduling, UUIDs and the inventory can vary. The harness observes a prepared filename before sending SIGKILL. Observation and delivery are separate calls. Writers use known payload digests and retry failed requests. Readers run during writes and shard corruption. The harness waits for the initial writes before sampling files, keeping readers active throughout repair. It then overwrites selected keys, deletes others and verifies the latest acknowledged value or 404 for every key. An interrupted request may have committed. This workload uses deterministic retry bodies and does not test linearizability.

## Earlier runs excluded from totals

The first [seed 461 trial](raw/chaos-461.log) at `7f30788` returned seven incorrect reads across two keys. Both still failed at final verification. The [saved piece hashes](raw/chaos-461-pieces.txt) show what happened. For each key, node A held the first parity piece in the third data slot. Its CRC was valid. Node C held parity computed over the damaged payload. The first mismatches preceded injection of bit rot.

The two restarted nodes were A and C. A stale endpoint mapping can send both prepares to the same member, where both share a temporary filename. The regression in `ClusterTest.rejectPrepareRoutedToAnotherLiveMember` reproduced acceptance of a misrouted write. Address reuse is a hypothesis because the original run did not capture DNS responses. Peers now check node identity on health probes and reject misdirected operations before staging bytes. The three trials above use this guard.

[181](raw/chaos-181.log) and [347](raw/chaos-347.log) also predate the fix. The earlier commands were `bash scripts/chaos.sh 181 263 347` and `bash scripts/chaos.sh 461`.

## Interrupted trials

[Seed 263](raw/chaos-263.log) was paused during verification. Docker Desktop restarted and reset the process counters. Node F lost its temporary volume. The verifier resumed against the same five persistent volumes, completed all checks and recorded no loss, wrong data or failed deletes. Its elapsed time includes suspension.

[Seed 713](raw/chaos-713.log) stopped at a DELETE assertion. [Journal recovery](raw/chaos-713-resume.log) checked every remaining payload and reported one disconnected delete check. The [signed recheck](raw/chaos-713-recheck.log) returned 404. The resumed error counts omit pilot reads before interruption. Subsequent seeds record retries for both live and deleted keys.

```sh
export COMPOSE_PROJECT_NAME=stashfault COMPOSE_FILE=deploy/docker-compose.yml:deploy/chaos.yml
docker compose up --build -d
(bash scripts/host.sh && python3 scripts/stash-chaos.py 713) >results/raw/chaos-713.log 2>&1
(bash scripts/host.sh && python3 scripts/stash-chaos.py 713 10000 results/raw/chaos-713.log) >results/raw/chaos-713-resume.log 2>&1
curl --silent --show-error --aws-sigv4 "aws:amz:us-east-1:s3" -u "$AWS_ACCESS_KEY_ID:$AWS_SECRET_ACCESS_KEY" -H "x-amz-content-sha256: UNSIGNED-PAYLOAD" -i localhost:9000/fault-713-00/k3975 >results/raw/chaos-713-recheck.log
```

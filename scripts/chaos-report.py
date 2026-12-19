"""Derive the report directly from each journal, checking its denominators."""
from pathlib import Path
from collections import Counter
import json, os
suffix=os.environ.get("RUN_LABEL","-bound")

totals=Counter()
errors=Counter()
rows=[]
sources=[]
for seed in (461,523,601):
    name=f"raw/chaos-{seed}{suffix}.log"
    log=(Path("results")/name).read_text().splitlines()
    entries=[json.loads(line) for line in log if line.startswith("{")]
    summary=entries[-1]
    assert summary["event"]=="summary"
    events=Counter(e["event"] for e in entries)
    sample=next(e for e in entries if e["event"]=="sample")
    assert sample["flips"]==next(e["count"] for e in entries if e["event"]=="all_flips_restored")
    assert summary["live"]==events["verify"] and summary["deleted"]==events["verify_delete"]
    assert len({e["key"] for e in entries if e["event"]=="put" and e["status"]==200})==summary["ack"]
    assert events["mismatch"]==summary["wrong"]
    columns=dict(keys=summary["ack"],checked=summary["live"],deletes=summary["deleted"],
                 lost=summary["lost"],wrong=summary["wrong"],failed_deletes=summary["delete_failures"],
                 flips=sample["flips"],sample=sample["files"],heals=summary["metrics_delta"].get("stash_healed_total",0),
                 detections=summary["metrics_delta"].get("stash_bit_rot_total",0))
    totals.update(columns)
    errors.update(summary["errors"])
    rows.append("|"+str(seed)+"|"+"|".join(map(str,columns.values()))+"|"+str(summary["t"])+"|")
    full=next(e for e in entries if e["event"]=="full_writes")
    sources.append(f"- [Seed {seed}]({name}) ran at `{log[1][:12]}` on {log[0]}. It recorded {events['kill']} kills, {events['start']} restarts, {events['pause']} pause, {full['count']} writes during ENOSPC and these client errors — `{summary['errors']}`.")
rows.append("|Total|"+"|".join(str(totals[k]) for k in columns)+"|—|")
report="""# Fault injection on Docker Desktop for macOS

The three uninterrupted seeds used an Apple M2 with 8 cores, 16 GiB RAM and SSD, macOS 27.0.1, Docker 29.2.0 and Temurin 25.0.5.1. Each log begins with the machine inventory. The six Docker nodes share one VM. Node F uses a bounded tmpfs to isolate the disk-full fault.

|Seed|Unique keys acknowledged|Live hashes checked|Deletes checked|Lost|Wrong reads|Delete check failures|Flips|Shard files sampled|Repair counters|CRC detections|Seconds|
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
"""+"\n".join(rows)+"\n\n"+"\n".join(sources)+f"""

Across these journals the client saw `{dict(errors)}`. A retry does not erase the original error. Counters come from final minus initial process metrics. Restarts reset counters and more than one read may detect the same bad piece. The number of flipped shards restored is independently checked against the original on-disk SHA-256 values.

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
"""
Path("results/chaos.md" if suffix=="-bound" else f"results/chaos{suffix}.md").write_text(report)
print(report)

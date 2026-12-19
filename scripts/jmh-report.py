"""Print exact throughput statistics from JMH JSON (one MiB per operation)."""
import json,statistics,sys
from decimal import Decimal as D
from pathlib import Path
from collections import defaultdict

root=Path(sys.argv[1] if len(sys.argv)>1 else "results/raw/bench")
runs=defaultdict(list)
for i in range(1,4):
    for e in (row for suite in ("loops","jmh") for row in json.loads((root/f"{suite}-{i}.json").read_text(),parse_float=D)):
        assert e["primaryMetric"]["scoreUnit"]=="ops/s" and e["threads"]==1
        name=e["benchmark"].split(".")[-1]
        if name=="parity": name += " "+e["params"]["index"]
        runs[name].append(e["primaryMetric"]["score"]*1048576/D(10**9))

assert len(runs)==16
print("|JMH operation|Median GB/s|Min GB/s|Max GB/s|")
print("|---|---:|---:|---:|")
for name,series in runs.items():
    assert len(series)==3
    print(f"|{name}|{statistics.median(series)}|{min(series)}|{max(series)}|")
print()
print("Highest median parity throughput came from",max((n for n in runs if n.startswith("parity")),key=lambda n:statistics.median(runs[n])))

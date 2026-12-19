"""Select the highest median single-thread parity throughput."""
import json
from decimal import Decimal
from pathlib import Path
from statistics import median

samples = {i: [] for i in range(12)}
for trial in range(1, 4):
    path = Path(f"results/raw/bench/loops-{trial}.json")
    for result in json.loads(path.read_text(), parse_float=Decimal):
        assert result["primaryMetric"]["scoreUnit"] == "ops/s"
        samples[int(result["params"]["index"])].append(result["primaryMetric"]["score"])
assert all(len(row) == 3 for row in samples.values())
print(max(samples, key=lambda i: median(samples[i])))

"""Check paired migration traces against the original count-only experiment."""
import csv
from pathlib import Path
import sys


def read(path):
    rows = {}
    with open(path, newline="") as src:
        for row in csv.DictReader(src):
            key = (int(row["workers"]), int(row["period_ms"]), int(row["seed"]), row["mode"])
            if key in rows:
                raise ValueError(f"duplicate trace {key}")
            rows[key] = {k: int(row[k]) for k in ("legit", "legit_admitted", "slow", "fast", "denied",
                                                   "rebalances", "protected_admitted", "open_admitted")}
    return rows


def check(path):
    original = read(Path(__file__).parent / "conservation-evidence" / "migration-initial.csv")
    result = read(path)
    expected = {(n, ms, seed, mode) for n in (2, 4, 8) for ms in (50, 250, 2500, 10000)
                for seed in (104729, 130363, 155921, 180749, 205019) for mode in ("adaptive-16", "conservation")}
    if set(original) != expected or set(result) != expected:
        raise ValueError("missing or unexpected worker count, period, seed or mode")
    for key, data in result.items():
        if data["legit"] != original[key]["legit"] or data["fast"] + data["slow"] != data["legit_admitted"]:
            raise ValueError(f"trace or counters disagree for {key}")
        if data["legit_admitted"] + data["denied"] != data["legit"]:
            raise ValueError(f"bad offered count for {key}")
        if key[-1] == "conservation":
            for field in ("protected_admitted", "open_admitted"):
                if data[field] < original[key][field]:
                    raise ValueError(f"{field} fell on {key}")
    for period in (50, 250, 2500, 10000, None):
        def total(rows, mode):
            return sum(data["slow"] for key, data in rows.items()
                       if key[-1] == mode and (period is None or key[1] == period))
        legacy = total(result, "adaptive-16")
        before = total(original, "conservation")
        after = total(result, "conservation")
        print(f"Period {period or 'all'} ms, slow admits: adaptive {legacy}, count {before}, exchange {after}")
        if period is None and after >= before:
            raise ValueError("exchange did not reduce aggregate slow admissions versus count-only escrow")


if __name__ == "__main__":
    check(sys.argv[1])

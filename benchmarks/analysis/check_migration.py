"""Check paired migration traces against the original count-only experiment."""
import csv
from pathlib import Path
import sys


def check_work(key, row):
    workers, _, _, mode = key
    values = {k: int(v) for k, v in row.items() if k not in ("mode", "shape")}
    if row["shape"] != "MIGRATING" or any(v < 0 for v in values.values()):
        raise ValueError(f"invalid migration counters for {key}")
    k = values["k"]
    admitted = values["fast"] + values["slow"]
    denied = values["global_denied"]
    if k != 4 or denied + values["cached_denied"] > values["denied"]:
        raise ValueError(f"bad cutoff or denial accounting for {key}")
    demand = values["short"] + values["cuts"]
    batch = sum(values[name] for name in ("warm_drops", "shortfall", "drains", "p_end")) // k
    attempts = values["slow"] + denied
    bound = min(admitted, demand, batch) + denied
    offers = values["legit"]
    expected = (attempts, bound, offers + workers * attempts, offers + workers * bound)
    actual = tuple(values[name] for name in ("global_attempts", "attempt_bound", "lock_calls", "lock_bound"))
    if expected != actual or attempts > bound or bound >= offers:
        raise ValueError(f"invalid or vacuous work bound for {key}: {expected}, {actual}")
    if mode == "conservation":
        charges = values["charges"]
        resets = values["exchanges"] + values["resets"]
        cost = values["reset_cost"]
        if not (admitted <= charges <= 2 * admitted and values["rebalances"] <= resets
                and workers * resets <= cost and cost + values["observations"] <= charges):
            raise ValueError(f"invalid observation budget for {key}")


def read(path, audit=False):
    rows = {}
    with open(path, newline="") as src:
        for row in csv.DictReader(src):
            key = (int(row["workers"]), int(row["period_ms"]), int(row["seed"]), row["mode"])
            if key in rows:
                raise ValueError(f"duplicate trace {key}")
            if audit:
                check_work(key, row)
            rows[key] = {k: int(v) for k, v in row.items() if k not in ("shape", "mode")}
    return rows


def check_pair(key, base, trial):
    for k in ("legit", "protected", "open", "abuse"):
        if trial[k] != base[k]:
            raise ValueError(f"offered {k} changed on {key}")
    for k in ("protected_admitted", "open_admitted"):
        if trial[k] < base[k]:
            raise ValueError(f"{k} fell on {key}")
    if trial["abuse_admitted"] > base["abuse_admitted"]:
        raise ValueError(f"abuse admissions rose on {key}")


def check_replay(path):
    with open(path, newline="") as src:
        pairs = {}
        for row in csv.DictReader(src):
            if row["mode"] not in ("adaptive-16", "coalesced"):
                continue
            key = (row["shape"], int(row["seed"]), row["mode"])
            if key in pairs:
                raise ValueError(f"duplicate replay {key}")
            pairs[key] = {k: int(v) for k, v in row.items() if k not in ("shape", "mode")}
    shapes = ("BALANCED", "SKEWED", "MIGRATING", "SPIKY", "OPEN_FLOOD", "INDISTINGUISHABLE")
    if len(pairs) != 36:
        raise ValueError("expected 18 paired replays")
    for shape in shapes:
        for seed in (93217, 17971, 41729):
            check_pair((shape, seed), pairs[shape, seed, "adaptive-16"], pairs[shape, seed, "coalesced"])


def check_traffic(baseline, candidate):
    def rows(path):
        result = {}
        with open(path, newline="") as src:
            for row in csv.DictReader(src):
                key = tuple(row[k] for k in ("scenario", "seed", "mode", "region", "traffic"))
                if key in result or int(row["unsafe_admitted"]):
                    raise ValueError(f"duplicate or unsafe traffic row {key}")
                result[key] = (int(row["offered"]), int(row["admitted"]))
        return result
    before, after = rows(baseline), rows(candidate)
    if before.keys() != after.keys() or sum(v[0] for v in before.values()) != 35_337_600:
        raise ValueError("incomplete full traffic suite")
    for key, (offered, admitted) in after.items():
        offers, previous = before[key]
        if offered != offers or (admitted < previous if key[-1].endswith("_legitimate") else admitted > previous):
            raise ValueError(f"traffic regression on {key}: {before[key]} -> {after[key]}")


def check(path, integrated=False):
    original = read(Path(__file__).parent / "conservation-evidence" / "migration-initial.csv")
    result = read(path, audit=True)
    expected = {(n, ms, seed, mode) for n in (2, 4, 8) for ms in (50, 250, 2500, 10000)
                for seed in (104729, 130363, 155921, 180749, 205019) for mode in ("adaptive-16", "conservation")}
    extra = {(*key[:3], "coalesced") for key in expected}
    if set(original) != expected or set(result) != expected | extra:
        raise ValueError("missing or unexpected worker count, period, seed or mode")
    for key, data in result.items():
        reference = key if key in original else (*key[:3], "adaptive-16")
        if key[-1] == "coalesced":
            check_pair(key, result[reference], data)
        if any(data[k] != original[reference][k] for k in ("legit", "protected", "open", "abuse")):
            raise ValueError(f"trace changed for {key}")
        if data["fast"] + data["slow"] != data["legit_admitted"] or (
                data["protected_admitted"] + data["open_admitted"] != data["legit_admitted"]):
            raise ValueError(f"trace or counters disagree for {key}")
        if data["legit_admitted"] + data["denied"] != data["legit"]:
            raise ValueError(f"bad offered count for {key}")
        if key[-1] == "conservation":
            for field in ("protected_admitted", "open_admitted"):
                if data[field] < original[key][field]:
                    raise ValueError(f"{field} fell on {key}")
    summary = {}
    for mode in ("adaptive-16", "conservation", "coalesced"):
        rows = [v for key, v in result.items() if key[-1] == mode]
        totals = {k: sum(v[k] for v in rows) for k in
                  ("legit", "legit_admitted", "slow", "global_attempts", "attempt_bound", "lock_calls", "lock_bound")}
        summary[mode] = totals
        print(f"{path} {mode}: {totals}")
    for metric in ("global_attempts", "lock_calls"):
        if summary["coalesced"][metric] >= summary["adaptive-16"][metric]:
            raise ValueError(f"no aggregate reduction in {metric} for {path}")
    # The historical count-only CSV was standalone. Do not compare its
    # slow-path totals to integrated runs with scalar fallback.
    if integrated:
        return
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
    path = Path(sys.argv[1])
    check(path)
    check(path.with_name("migration-integrated.csv"), integrated=True)
    check_replay(path.with_name("replay.csv"))
    if len(sys.argv) > 2:
        check_traffic(*sys.argv[2:])

#!/usr/bin/env python3
"""Retain JMH aggregate metrics, event counters and per-fork histogram summaries."""
import argparse
import collections
import csv
import hashlib
import json
import math
from pathlib import Path

CASES = {
    "primitive-exact-p1.json": "historical-primitive",
    "candidate-p1.json": "release",
    "composite-spins.json": "composite-spins",
    "escrow-burst.json": "escrow-burst",
    "sketch-depth.json": "sketch-depth",
}


def fork_metrics(iterations):
    hist = collections.Counter()
    for iteration in iterations:
        for value, count in iteration:
            hist[value] += count
    total = sum(hist.values())
    if not total:
        raise ValueError("empty JMH sample histogram")
    values = sorted(hist.items())
    quantiles = []
    for p in (0.5, 0.99, 0.999):
        rank = math.ceil(p * total)
        cumulative = 0
        for value, count in values:
            cumulative += count
            if cumulative >= rank:
                quantiles.append(value)
                break
    return [total, sum(v * n for v, n in values) / total, *quantiles]


def summarize(source, output):
    output.mkdir(parents=True, exist_ok=True)
    checksums = {}
    with (output / "jmh-summary.csv").open("w", newline="") as summary, \
            (output / "jmh-forks.csv").open("w", newline="") as forks:
        a = csv.writer(summary, lineterminator="\n")
        b = csv.writer(forks, lineterminator="\n")
        a.writerow(["suite", "benchmark", "parameters", "mode", "threads", "forks", "warmup_iterations",
                    "warmup_time", "measurement_iterations", "measurement_time", "score", "score_unit",
                    "p50_ns", "p99_ns", "p999_ns", "allowed_events", "denied_events", "allocation_B_per_op"])
        b.writerow(["suite", "benchmark", "parameters", "fork", "samples", "histogram_mean_ns",
                    "p50_ns_nearest_rank", "p99_ns_nearest_rank", "p999_ns_nearest_rank"])
        for filename, suite in CASES.items():
            raw = (source / filename).read_bytes()
            checksums[filename] = hashlib.sha256(raw).hexdigest()
            rows = json.loads(raw)
            if not rows:
                raise ValueError(f"missing benchmark results: {filename}")
            for row in rows:
                metric = row["primaryMetric"]
                percentiles = metric.get("scorePercentiles", {})
                sample = row["mode"] == "sample"
                secondary = row["secondaryMetrics"]
                parameters = ";".join(f"{k}={v}" for k, v in sorted(row.get("params", {}).items()))
                name = row["benchmark"].split(".")[-2] + "." + row["benchmark"].split(".")[-1]
                a.writerow([suite, name, parameters, row["mode"], row["threads"], row["forks"],
                            row["warmupIterations"], row["warmupTime"], row["measurementIterations"],
                            row["measurementTime"], metric["score"], metric["scoreUnit"],
                            percentiles.get("50.0", "") if sample else "",
                            percentiles.get("99.0", "") if sample else "",
                            percentiles.get("99.9", "") if sample else "",
                            secondary["allowed"]["score"], secondary["denied"]["score"],
                            secondary.get("gc.alloc.rate.norm", {}).get("score", "")])
                if sample:
                    if len(metric["rawDataHistogram"]) != row["forks"]:
                        raise ValueError("incomplete fork histogram")
                    for i, fork in enumerate(metric["rawDataHistogram"], 1):
                        b.writerow([suite, name, parameters, i, *fork_metrics(fork)])
    (output / "raw-jmh-sha256.json").write_text(json.dumps(checksums, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    summarize(args.source, args.output)

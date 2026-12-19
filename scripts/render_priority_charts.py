#!/usr/bin/env python3
"""Render the diagnostic investigation charts from committed CSVs."""
import csv
from pathlib import Path
from statistics import mean

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

ROOT = Path(__file__).resolve().parents[1] / "docs" / "assets" / "benchmarks"
DATA = ROOT / "data" / "priority-investigation"
OUTPUT = ROOT / "priority-investigation"
OUTPUT.mkdir(parents=True, exist_ok=True)
plt.rcParams.update({"font.family": "DejaVu Sans", "svg.fonttype": "none",
                     "svg.hashsalt": "ratebraid-priority", "axes.spines.top": False,
                     "axes.spines.right": False, "axes.axisbelow": True})
TEAL = "#168277"
NAVY = "#172c46"
GRAY = "#e4eaf0"


def rows(name):
    with (DATA / name).open(newline="") as file:
        return list(csv.DictReader(file))


def finish(fig, name):
    path = OUTPUT / (name + ".svg")
    fig.savefig(path, metadata={"Date": None}, facecolor="white")
    path.write_text("\n".join(line.rstrip() for line in path.read_text().splitlines()) + "\n")
    plt.close(fig)


def main():
    spin = [r for r in rows("jmh-summary.csv") if r["suite"] == "composite-spins"]
    spin.sort(key=lambda r: int(r["parameters"].split("=")[1]))
    fig, axes = plt.subplots(1, 2, figsize=(10.5, 3.9))
    fig.suptitle("Composite lock waiting: median versus tail", x=.08, ha="left",
                 fontweight="bold", fontsize=17, color=NAVY)
    fig.subplots_adjust(left=.10, right=.95, top=.78, bottom=.23, wspace=.38)
    labels = [r["parameters"].split("=")[1] for r in spin]
    axes[0].bar(labels, [float(r["p50_ns"]) for r in spin], color=TEAL)
    axes[0].set_ylabel("p50 (ns)")
    axes[1].bar(labels, [float(r["p99_ns"])/1000 for r in spin], color="#687e91")
    axes[1].set_ylabel("p99 (µs)")
    for ax in axes:
        ax.set_xlabel("Composite wait spins")
        ax.grid(axis="y", color=GRAY)
    finish(fig, "composite-spins")

    data = rows("cardinality-tuning.csv")
    depths = [2, 4, 8]
    denials = [mean(int(r["distinct_conservative_denials"]) for r in data
                    if int(r["depth"]) == d and int(r["primitive_array_bytes"]) == 6291456
                    and int(r["hot_capacity"]) == 65536) for d in depths]
    bench = [r for r in rows("jmh-summary.csv") if r["suite"] == "sketch-depth"
             and r["benchmark"].endswith(".unique")]
    costs = [float(next(r["score"] for r in bench if r["parameters"] == f"depth={d}")) for d in depths]
    fig, axes = plt.subplots(1, 2, figsize=(10.5, 3.9))
    fig.suptitle("Same array memory, different collision and CPU costs", x=.08, ha="left",
                 color=NAVY, fontweight="bold", fontsize=17)
    fig.subplots_adjust(left=.13, right=.96, top=.78, bottom=.23, wspace=.4)
    labels = ["2 × 131k", "4 × 65k", "8 × 32k"]
    axes[0].bar(labels, denials, color=TEAL)
    axes[0].set_ylabel("Mean distinct false denials / 900k")
    axes[1].bar(labels, costs, color="#687e91")
    axes[1].set_ylabel("Unique-key mean (ns/op)")
    for ax in axes:
        ax.set_xlabel("Depth × width (6 MiB arrays)")
        ax.grid(axis="y", color=GRAY)
    finish(fig, "same-memory")

    replay = [r for r in rows("leakage-sweep.csv") if r["region"] == "all"]
    values = sorted({float(r["configured_leakage"]) for r in replay})
    goodput = [100 * sum(int(r["legit_admitted"]) for r in replay if float(r["configured_leakage"]) == v) /
               sum(int(r["legit"]) for r in replay if float(r["configured_leakage"]) == v) for v in values]
    fig, ax = plt.subplots(figsize=(10.5, 4.2))
    fig.suptitle("Legitimate goodput falls as eligibility leakage rises", x=.08, ha="left",
                 color=NAVY, fontweight="bold", fontsize=17)
    fig.subplots_adjust(left=.13, right=.94, top=.82, bottom=.18)
    ax.plot([100*v for v in values], goodput, marker="o", color=TEAL, lw=2)
    ax.axhline(90, color="#687e91", linestyle="--", label="Illustrative 90% objective")
    ax.set_xlabel("Configured abuse eligibility leakage (%)")
    ax.set_ylabel("Legitimate offered work admitted (%)")
    ax.set_ylim(0, 105)
    ax.grid(color=GRAY)
    ax.legend(frameon=False)
    finish(fig, "leakage")


if __name__ == "__main__":
    main()

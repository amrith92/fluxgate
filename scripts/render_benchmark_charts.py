#!/usr/bin/env python3
"""Render the published Ratebraid benchmark snapshot from checked-in data."""
from __future__ import annotations

import argparse
import csv
from collections import defaultdict
from pathlib import Path
from statistics import mean

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.ticker import PercentFormatter
import numpy as np

ROOT = Path(__file__).resolve().parents[1] / "docs" / "assets" / "benchmarks"
NAVY = "#172c46"
BLUE = "#1967a6"
TEAL = "#168277"
AMBER = "#bd6b18"
GRAY = "#a5b2bf"
GRID = "#e4eaf0"

plt.rcParams.update({
    "font.family": "DejaVu Sans",
    "font.size": 11,
    "axes.labelcolor": NAVY,
    "xtick.color": NAVY,
    "ytick.color": NAVY,
    "text.color": NAVY,
    "axes.spines.top": False,
    "axes.spines.right": False,
    "axes.spines.left": False,
    "axes.spines.bottom": False,
    "axes.axisbelow": True,
    "svg.fonttype": "none",
    "svg.hashsalt": "ratebraid-benchmark-v1",
})


def load(name):
    with (ROOT / "data" / name).open(newline="") as f:
        return list(csv.DictReader(f))


def total(rows, key):
    return sum(int(r[key]) for r in rows)


def pct(rows, numerator, denominator):
    return 100 * total(rows, numerator) / total(rows, denominator)


def select(rows, **fields):
    return [r for r in rows if all(r[k] == v for k, v in fields.items())]


def canvas(title, subtitle, height=4.5, cols=1):
    fig, axes = plt.subplots(1, cols, figsize=(10.6, height), squeeze=False)
    fig.patch.set_facecolor("white")
    fig.suptitle(title, x=.06, y=1-.07/height, ha="left", va="top", fontsize=18, fontweight="bold")
    fig.text(.06, 1-.42/height, subtitle, ha="left", va="top", fontsize=10.5, color="#43576c")
    return fig, axes[0]


def horizontal(ax, labels, maximum, xlabel):
    ax.set_yticks(range(len(labels)), labels)
    ax.invert_yaxis()
    ax.set_xlim(0, maximum)
    ax.set_xlabel(xlabel)
    ax.grid(axis="x", color=GRID)
    ax.tick_params(length=0)


def annotate(ax, bars, values, fmt, pad):
    for bar, value in zip(bars, values):
        ax.text(value + pad, bar.get_y() + bar.get_height() / 2, fmt(value),
                va="center", ha="left", fontsize=10, color=NAVY)


def legend(ax, **kw):
    return ax.legend(frameon=False, loc="upper left", bbox_to_anchor=(0, 1.09),
                     ncol=3, fontsize=10, **kw)


def save(fig, name, output, preview=None):
    fig.savefig(output / (name + ".svg"), format="svg",
                metadata={"Date": None}, facecolor="white")
    # Matplotlib emits trailing spaces inside SVG path definitions.
    path = output / (name + ".svg")
    path.write_text("\n".join(line.rstrip() for line in path.read_text().splitlines()) + "\n", encoding="utf-8")
    if preview:
        fig.savefig(preview / (name + ".png"), dpi=125, facecolor="white")
    plt.close(fig)


def render(output, preview=None):
    cardinality = load("cardinality.csv")
    traffic = load("traffic-shapes.csv")
    lanes = load("admission-lanes.csv")
    escrow = load("escrow-replay.csv")
    jmh = load("jmh-summary.csv")
    output.mkdir(parents=True, exist_ok=True)
    if preview:
        preview.mkdir(parents=True, exist_ok=True)

    groups = defaultdict(list)
    for row in cardinality:
        assert int(row["accepted"]) + int(row["conservative_denials"]) == int(row["unique"])
        groups[int(row["width"])].append(row)
    widths = sorted(groups)
    mem = [float(groups[w][0]["primitive_array_mib"]) for w in widths]
    vals = [[int(r["conservative_denials"]) for r in groups[w]] for w in widths]
    means = [mean(v) for v in vals]
    fig, (ax,) = canvas("A wider sketch reduces conservative false denials",
                        "1 million distinct keys / 60 logical seconds · depth 4 · 3 independent JVM runs per width", 4.7)
    fig.subplots_adjust(left=.13, right=.93, bottom=.18, top=.78)
    ax.plot(mem, means, color=TEAL, lw=2, marker="o", markersize=8)
    ax.errorbar(mem, means, yerr=[[m-min(v) for m,v in zip(means,vals)],
                                 [max(v)-m for m,v in zip(means,vals)]],
                color=TEAL, capsize=5, lw=1.8, linestyle="none")
    ax.set_yscale("log")
    ax.set_ylim(max(1, min(map(min, vals)) / 2), max(map(max, vals)) * 2.8)
    ax.set_xlim(min(mem)-2, max(mem)+3)
    ax.set_xticks(mem, [f"{m:g} MiB\nwidth {w:,}" for m,w in zip(mem,widths)])
    ax.set_xlabel("Primitive debt and observation arrays per policy (estimated, not heap)")
    ax.set_ylabel("False denials per 1M keys (log scale)")
    ax.grid(axis="y", color=GRID, which="both", alpha=.7)
    for x, m, v in zip(mem, means, vals):
        ax.annotate(f"{m:,.0f}\n{min(v):,}–{max(v):,} range", (x,m),
                    xytext=(0,15), textcoords="offset points", ha="center",
                    fontsize=10, color=NAVY)
    save(fig, "cardinality", output, preview)

    # Gate on configured trust classes, not ground-truth legitimate/abuse labels.
    assert total(traffic, "unsafe_admitted") == 0
    classes = defaultdict(list)
    overall = defaultdict(list)
    for r in traffic:
        k = r["scenario"], r["mode"], r["seed"]
        trust = "verified" if r["traffic"] in ("verified_legitimate", "attack_verified") else "anonymous"
        classes[k + (trust,)].append(r)
        overall[k].append(r)
    scenarios = ["EXPECTED","SPIKY","WEIBULL","LOG_NORMAL","STUDENT_T","DOS_HIGH",
                 "DOS_EXPECTED","DOS_IN_PROFILE","DDOS_HIGH","DDOS_HIGH_SPIKY",
                 "DDOS_EXPECTED","DDOS_EXPECTED_VERIFIED"]
    names = ["Expected","Periodic spikes","Weibull","Log-normal","Student's t",
             "Concentrated flood","Concentrated normal volume","Concentrated in profile",
             "Distributed flood","Spiky distributed flood","Distributed normal volume",
             "Verified normal volume"]
    worst = [min(pct(v,"admitted","ideal_admitted") for k,v in classes.items() if k[0]==s)
             for s in scenarios]
    worst_overall = [min(pct(v,"admitted","ideal_admitted") for k,v in overall.items() if k[0]==s)
                     for s in scenarios]
    assert min(worst) >= 99 and min(worst_overall) >= 99
    fig,(ax,) = canvas("Ratebraid tracks the exact reference across traffic shapes",
                      "Worst observed retained reference admissions per scenario · 72 scenario/path/seed combinations", 6.3)
    fig.subplots_adjust(left=.25,right=.91,bottom=.13,top=.80)
    y=np.arange(len(names))
    ax.axvline(99,color=AMBER,ls="--",lw=1.4,label="99% acceptance gate")
    ax.scatter(worst,y+.13,color=TEAL,s=50,label="Worst trust class",zorder=4)
    ax.scatter(worst_overall,y-.13,color=BLUE,marker="D",s=30,label="Worst overall",zorder=4)
    ax.set_yticks(y,names); ax.invert_yaxis(); ax.set_xlim(98.8,100.2)
    ax.set_xlabel("Admitted / exact reference admitted (%) — zoomed axis")
    ax.grid(axis="x",color=GRID); ax.tick_params(length=0)
    ax.xaxis.set_major_formatter(PercentFormatter(100,decimals=1))
    legend(ax)
    save(fig,"reference-fidelity",output,preview)

    base = select(traffic,mode="BOUND_CORE")
    labels=["Member A · 80% attack load","Member B · 15% attack load","Member C · 5% attack load"]
    v0=[pct(select(base,scenario="EXPECTED",region=r,traffic="verified_legitimate"),"admitted","offered") for r in "abc"]
    vf=[pct(select(base,scenario="DDOS_HIGH",region=r,traffic="verified_legitimate"),"admitted","offered") for r in "abc"]
    af=[pct(select(base,scenario="DDOS_HIGH",region=r,traffic="anonymous_legitimate"),"admitted","offered") for r in "abc"]
    fig,(ax,) = canvas("Static regional quotas protect the verified class",
                       "2.4M additional anonymous events per 60s trace · three seeds · static 50:30:20 entitlement", 4.7)
    fig.subplots_adjust(left=.28,right=.92,top=.73,bottom=.14)
    y=np.arange(3); h=.22
    for values,off,color,label in [(v0,-h,GRAY,"Verified · baseline"),(vf,0,TEAL,"Verified · flood"),(af,h,AMBER,"Anonymous · flood")]:
        bars=ax.barh(y+off,values,height=h*.88,color=color,label=label)
        annotate(ax,bars,values,lambda x:f"{x:.2f}%",.8)
    horizontal(ax,labels,114,"Legitimate requests admitted / offered (%)")
    ax.set_xticks([0,25,50,75,100]); ax.xaxis.set_major_formatter(PercentFormatter(100))
    legend(ax)
    save(fig,"regional-isolation",output,preview)

    lane_modes=["SHARED","RESERVED","SHARED_EXCESS","LEAKAGE_LOW","LEAKAGE_HIGH"]
    lane_names=["Shared only","Reserved 75:25","Reserved + 20% excess","0.1% injected leakage","0.5% injected leakage"]
    selected=[select(lanes,scenario="FLOOD",region="all",mode=m) for m in lane_modes]
    eligible=[pct(v,"eligible_legit_admitted","legit") for v in selected]
    open_=[pct(v,"open_legit_admitted","legit") for v in selected]
    all_=[a+b for a,b in zip(eligible,open_)]
    fig,(ax,)=canvas("Trusted lanes recover legitimate work during saturation",
                     "Sustained 40,000 extra events/s · 3 seeds · eligibility supplied by the application",4.9)
    fig.subplots_adjust(left=.27,right=.92,top=.76,bottom=.14)
    y=np.arange(len(lane_names))
    ax.barh(y,eligible,color=TEAL,label="Eligible legitimate admits")
    ax.barh(y,open_,left=eligible,color=AMBER,label="Open legitimate admits")
    for i,value in enumerate(all_):
        ax.text(value+1,i,f"{value:.1f}%",va="center",fontsize=11,fontweight="bold")
    horizontal(ax,lane_names,112,"Share of all legitimate offered requests admitted")
    ax.set_xticks([0,25,50,75,100]); ax.xaxis.set_major_formatter(PercentFormatter(100))
    legend(ax)
    save(fig,"lane-goodput",output,preview)

    def find(suite, case):
        r=select(jmh,suite=suite,benchmark=case)
        assert len(r)==1,(suite,case)
        return r[0]

    def compare_chart(title,subtitle,labels,cases,old,new,metrics,name):
        fig,axes=canvas(title,subtitle,4.6,cols=2)
        fig.subplots_adjust(left=.15,right=.94,top=.73,bottom=.17,wspace=.42)
        for ax,(key,scale,xlabel,fmt) in zip(axes,metrics):
            values=[[float(find(s,c)[key])*scale for c in cases] for s in (old,new)]
            vmax=max(v for vs in values for v in vs)
            y=np.arange(len(labels));h=.32
            for vs,off,color,lab in [(values[0],-h/2,GRAY,"Archived baseline"),(values[1],h/2,TEAL,"Ratebraid 1.0.0")]:
                bars=ax.barh(y+off,vs,height=h*.85,color=color,label=lab)
                annotate(ax,bars,vs,fmt,vmax*.025)
            horizontal(ax,labels,vmax*1.27,xlabel)
        legend(axes[0])
        save(fig,name,output,preview)

    cases=[f"AdmissionPathBenchmark.{k}" for k in ("hot","unique","composite","facade")]
    compare_chart("Less work and allocation on common admission paths",
                  "Same-runner baseline comparison · JMH average time · 1 thread · 1 fork",
                  ["Hot","Unique","Composite","Facade"],cases,
                  "baseline-single-thread","candidate-single-thread",
                  [("score",1,"Average time (ns/op)",lambda x:f"{x:,.0f}"),
                   ("allocation_B_per_op",1,"Allocation (B/op)",lambda x:"≈0" if x<.01 else f"{x:,.0f}")],
                  "admission-cost")
    compare_chart("Contention improvements vary by workload and percentile",
                  "Same-runner comparison · four threads · JMH sample time · lower is better",
                  ["Bound hot","Bound unique","Bound composite"],
                  [f"AdmissionPathBenchmark.{k}" for k in ("boundHot","boundUnique","boundComposite")],
                  "baseline-contention","candidate-contention",
                  [("p99_ns",.001,"p99 (µs)",lambda x:f"{x:.1f}"),
                   ("p999_ns",.001,"p99.9 (µs)",lambda x:f"{x:.1f}")],
                  "contention-tail")

    shapes=["BALANCED","SKEWED","MIGRATING","SPIKY","OPEN_FLOOD","INDISTINGUISHABLE"]
    names=["Balanced","Skewed","Migrating hot worker","Spiky","Open-lane flood","Indistinguishable"]
    fig,(ax,)=canvas("Adaptive local escrow avoids stranded worker capacity",
                      "Four workers · three seeds · identical offered traces · 20 logical seconds per replay",6)
    fig.subplots_adjust(left=.25,right=.92,top=.78,bottom=.13)
    y=np.arange(len(shapes));h=.23
    for m,off,color,label in [("shared",-h,GRAY,"Shared"),("fixed",0,AMBER,"Fixed partition"),("adaptive-16",h,TEAL,"Adaptive escrow")]:
        values=[pct(select(escrow,shape=s,mode=m),"legit_admitted","legit") for s in shapes]
        bars=ax.barh(y+off,values,height=h*.86,color=color,label=label)
        annotate(ax,bars,values,lambda x:f"{x:.2f}%",.8)
    horizontal(ax,names,113,"Legitimate offered requests admitted (%)")
    ax.set_xticks([0,25,50,75,100]); ax.xaxis.set_major_formatter(PercentFormatter(100))
    legend(ax)
    save(fig,"escrow-goodput",output,preview)

    fig,axes=canvas("Worker-local credits can reduce aggregate contention",
                    "Two bound aggregate budgets · four threads · JMH controlled ample-capacity cases",3.9,cols=2)
    fig.subplots_adjust(left=.20,right=.94,top=.76,bottom=.20,wspace=.65)
    for ax,suite,key,scale,label in [(axes[0],"escrow-throughput","score",1e-6,"Million operations/s"),
                                    (axes[1],"escrow-latency","p99_ns",.001,"p99 (µs)")]:
        v=[float(find(suite,f"EscrowAdmissionBenchmark.{c}")[key])*scale for c in ["pinned","integrated"]]
        bars=ax.barh([0,1],v,color=[GRAY,TEAL],height=.48)
        annotate(ax,bars,v,lambda x:f"{x:.2f}",max(v)*.03)
        horizontal(ax,["Shared scalar","Integrated escrow"],max(v)*1.26,label)
    save(fig,"escrow-performance",output,preview)


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output",type=Path,default=ROOT)
    parser.add_argument("--preview",type=Path)
    args=parser.parse_args()
    render(args.output,args.preview)

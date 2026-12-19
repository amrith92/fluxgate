#!/usr/bin/env bash
# Same checkout, same workload and JVM. Historical comparisons are intentionally separate.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew :core:trafficShapeExperiment :core:admissionLaneExperiment :core:localEscrowExperiment \
  :core:incrementalTrafficShapeExperiment :core:gatedTrafficShapeExperiment :core:coalescedTrafficShapeExperiment \
  :core:conservationTrafficShapeExperiment :core:conservationAdmissionLaneExperiment :benchmarks:jmhJar
python3 benchmarks/analysis/check_migration.py core/build/reports/local-escrow/migration.csv \
  core/build/reports/traffic-shapes/traffic-shapes.csv core/build/reports/conservation/coalesced.csv \
  core/build/reports/conservation/gated.csv core/build/reports/conservation/incremental.csv
./gradlew :core:localEscrowExperiment -PescrowHoldout
python3 benchmarks/analysis/check_migration.py core/build/reports/local-escrow-holdout/migration.csv --holdout
JAR=$(find benchmarks/build/libs -name '*-jmh.jar' -print -quit)
test -n "$JAR"
OUT=benchmarks/build/conservation
mkdir -p "$OUT"
run() {
  local engine=$1 threads=$2 mode=$3 filter=$4 name=$5
  java -jar "$JAR" "$filter" -t "$threads" -bm "$mode" -tu ns -foe true -f 1 -wi 1 -i 2 -w 1s -r 1s \
    -prof gc -rf json -rff "$OUT/$name.json" \
    -jvmArgsAppend "-Dratebraid.benchmark.engine=$engine -Xms512m -Xmx512m"
}
for engine in legacy fixed; do
  run "$engine" 1 avgt '.*AdmissionPathBenchmark\.(boundHot|boundUnique|boundComposite|boundLanes)$' "$engine-single"
  run "$engine" 4 sample '.*AdmissionPathBenchmark\.(boundHot|boundComposite|boundLanes)$' "$engine-contended"
done
run elided 1 avgt '.*AdmissionPathBenchmark\.boundLanes$' elided-single
run elided 4 sample '.*AdmissionPathBenchmark\.boundLanes$' elided-contended
run fixed 1 avgt '.*CompiledPlanBenchmark\.admit$' compiled-single
run fixed 4 sample '.*CompiledPlanBenchmark\.admit$' compiled-contended
run adaptive16 4 sample '.*EscrowAdmissionBenchmark\.(integrated|integratedMixed)$' adaptive16-escrow
# The historical legacy rotation already uses adaptive-16, the legacy mixed benchmark uses 64.
run all 4 sample '.*GlobalReclaimBenchmark\.reclaim$' forced
run all 4 sample '.*SelectiveReclaimBenchmark\.overlap$' overlap
for engine in legacy conservation coalesced gated incremental; do
  run "$engine" 1 sample '.*MigratingEscrowBenchmark\.rotating$' "$engine-rotation"
  run "$engine" 4 sample '.*EscrowAdmissionBenchmark\.(integrated|integratedMixed)$' "$engine-escrow"
done
# These benchmark budgets intentionally have ample capacity. A fast rejection
# must never be mistaken for faster successful admission.
python3 - "$OUT" <<'PY'
import json
import pathlib
import sys

out = pathlib.Path(sys.argv[1])
expected = {"legacy-single": 4, "fixed-single": 4, "legacy-contended": 3, "fixed-contended": 3,
            "elided-single": 1, "elided-contended": 1, "legacy-escrow": 2, "conservation-escrow": 2,
            "legacy-rotation": 4, "conservation-rotation": 4, "coalesced-rotation": 4,
            "adaptive16-escrow": 2, "coalesced-escrow": 2, "compiled-single": 3, "compiled-contended": 3,
            "gated-rotation": 4, "gated-escrow": 2, "forced": 9, "overlap": 6,
            "incremental-rotation": 4, "incremental-escrow": 2}
for name, count in expected.items():
    path = out / (name + ".json")
    rows = json.loads(path.read_text())
    assert len(rows) == count, (path, len(rows), count)
    if name in ("forced", "overlap"):
        engines = {"adaptive16", "incremental"} if name == "overlap" else {"adaptive16", "incremental", "gated"}
        sizes = {"8", "16", "64"} if name == "overlap" else {"4", "16", "64"}
        assert {(x["params"]["engine"], x["params"]["workers"]) for x in rows} == {
            (e, n) for e in engines for n in sizes}
    for result in rows:
        counters = result["secondaryMetrics"]
        if name == "overlap":
            # The group teardown rejects denials and requires real peer transfers.
            for role in ("borrower", "unrelated"):
                assert counters[role]["scorePercentiles"]["99.0"] > 0
            continue
        assert counters["allowed"]["score"] > 0, (path, result["benchmark"], "no successful admissions")
        assert counters["denied"]["score"] == 0, (path, result["benchmark"], "unexpected denial")
PY

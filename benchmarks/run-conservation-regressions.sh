#!/usr/bin/env bash
# Same checkout, same workload and JVM. Historical comparisons are intentionally separate.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew :core:trafficShapeExperiment :core:admissionLaneExperiment :core:localEscrowExperiment \
  :core:conservationTrafficShapeExperiment :core:conservationAdmissionLaneExperiment :benchmarks:jmhJar
python3 benchmarks/analysis/check_migration.py core/build/reports/local-escrow/migration.csv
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
for engine in legacy conservation; do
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
            "legacy-rotation": 4, "conservation-rotation": 4}
for name, count in expected.items():
    path = out / (name + ".json")
    rows = json.loads(path.read_text())
    assert len(rows) == count, (path, len(rows), count)
    for result in rows:
        counters = result["secondaryMetrics"]
        assert counters["allowed"]["score"] > 0, (path, result["benchmark"], "no successful admissions")
        assert counters["denied"]["score"] == 0, (path, result["benchmark"], "unexpected denial")
PY

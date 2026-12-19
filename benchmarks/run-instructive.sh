#!/usr/bin/env bash
# Run an uninstrumented JMH reference and the same cases with Instructive, then decode
# the raw recordings. No tool is downloaded implicitly. Only use a trusted agent jar.
set -euo pipefail

usage() {
  cat <<'USAGE'
Usage: bash benchmarks/run-instructive.sh INSTRUCTIVE_DIST NEW_OUTPUT_DIR [BENCHMARK_REGEX]

The distribution must contain bin/instructive and lib/agent.jar.
Environment settings: THREADS=4 FORKS=1 WARMUP_ITERATIONS=3 WARMUP_SECONDS=5
                      MEASUREMENT_ITERATIONS=2 MEASUREMENT_SECONDS=5
                      JMH_JAR=/absolute/path/to/previously-built-jmh.jar (optional)
USAGE
}

if [[ $# -lt 2 || $# -gt 3 ]]; then
  usage >&2
  exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="$(cd "$1" && pwd)"
AGENT="$DIST/lib/agent.jar"
CLI="$DIST/bin/instructive"
OUT="$2"
BENCHMARK_REGEX="${3:-.*EscrowAdmissionBenchmark\.(pinned|adaptive|integrated|integratedMixed|forcedReclaim)$}"

if [[ ! -f "$AGENT" || ! -x "$CLI" ]]; then
  echo "No usable agent/CLI in $DIST; build Instructive :cli:dist or unpack its release." >&2
  exit 2
fi
if [[ "$AGENT" == *\"* ]]; then
  echo "JMH JVM argument parsing does not support a double quote in the agent path" >&2
  exit 2
fi

THREADS="${THREADS:-4}"
FORKS="${FORKS:-1}"
WARMUP_ITERATIONS="${WARMUP_ITERATIONS:-3}"
WARMUP_SECONDS="${WARMUP_SECONDS:-5}"
MEASUREMENT_ITERATIONS="${MEASUREMENT_ITERATIONS:-2}"
MEASUREMENT_SECONDS="${MEASUREMENT_SECONDS:-5}"
for value in "$THREADS" "$FORKS" "$WARMUP_ITERATIONS" "$WARMUP_SECONDS" "$MEASUREMENT_ITERATIONS" "$MEASUREMENT_SECONDS"; do
  if [[ ! "$value" =~ ^[1-9][0-9]*$ ]]; then
    echo "Thread, fork, iteration and duration settings must be positive integers" >&2
    exit 2
  fi
done

# Refuse to mix old recordings and new runs or let outputs overwrite each other.
mkdir -p "$(dirname "$OUT")"
mkdir "$OUT"
OUT="$(cd "$OUT" && pwd)"
mkdir "$OUT/recordings"

cd "$ROOT"
if [[ -z "${JMH_JAR:-}" ]]; then
  ./gradlew :benchmarks:jmhJar
  shopt -s nullglob
  jars=(benchmarks/build/libs/*-jmh.jar)
  if [[ ${#jars[@]} -ne 1 ]]; then
    echo "Specify JMH_JAR explicitly when there is not exactly one JMH jar" >&2
    exit 2
  fi
  JMH_JAR="$ROOT/${jars[0]}"
fi

if [[ ! -f "$JMH_JAR" ]]; then
  echo "JMH JAR does not exist: $JMH_JAR" >&2
  exit 2
fi

JAVA=java
if [[ -n "${JAVA_HOME:-}" ]]; then
  JAVA="$JAVA_HOME/bin/java"
fi

# The CLI uses JAVA_HOME/bin/java if provided or java on PATH; use the same JDK.
# Use Python's portable hash API (macOS and Linux) to record exact artifacts.
{
  echo "revision=$(git rev-parse HEAD)"
  printf 'dirty_changes\n'
  git status --porcelain --untracked-files=normal
  printf 'benchmark=%s\nthreads=%s\nforks=%s\nwarmup=%sx%s s\nmeasurement=%sx%s s\n' \
    "$BENCHMARK_REGEX" "$THREADS" "$FORKS" "$WARMUP_ITERATIONS" "$WARMUP_SECONDS" \
    "$MEASUREMENT_ITERATIONS" "$MEASUREMENT_SECONDS"
  uname -a
  "$JAVA" -version
  if command -v lscpu >/dev/null; then
    lscpu || echo "CPU details unavailable (restricted environment)"
  elif [[ "$(uname -s)" == Darwin ]]; then
    sysctl -n machdep.cpu.brand_string hw.ncpu hw.memsize || echo "CPU details unavailable"
  fi
  python3 - "$JMH_JAR" "$AGENT" "$CLI" <<'PY'
import hashlib
import sys
from pathlib import Path
for name in sys.argv[1:]:
    path = Path(name)
    print(f"sha256 {hashlib.sha256(path.read_bytes()).hexdigest()} {path}")
PY
} > "$OUT/environment.txt" 2>&1

common=("$BENCHMARK_REGEX" -bm thrpt -tu s -t "$THREADS" -f "$FORKS"
        -wi "$WARMUP_ITERATIONS" -w "${WARMUP_SECONDS}s"
        -i "$MEASUREMENT_ITERATIONS" -r "${MEASUREMENT_SECONDS}s"
        -foe true -rf json)

"$JAVA" -jar "$JMH_JAR" "${common[@]}" -rff "$OUT/reference.json" | tee "$OUT/reference.log"
"$JAVA" -jar "$JMH_JAR" "${common[@]}" -rff "$OUT/profiled.json" \
  -jvmArgsAppend "\"-javaagent:$AGENT\" --enable-native-access=ALL-UNNAMED" \
  -prof "io.ratebraid.benchmarks.InstructiveProfiler:$OUT/recordings" | tee "$OUT/profiled.log"

# Fail a smoke run that silently produced no readable instruction recording.
shopt -s nullglob
recordings=("$OUT"/recordings/*.rec)
python3 - "$OUT" "$FORKS" "$MEASUREMENT_ITERATIONS" <<'PYTHON'
import json
import sys
from collections import Counter
from pathlib import Path

out = Path(sys.argv[1])
reference = json.loads((out / "reference.json").read_text())
profiled = json.loads((out / "profiled.json").read_text())

def cases(rows):
    return Counter((row["benchmark"], tuple(sorted(row.get("params", {}).items())),
                    row["threads"], row["mode"]) for row in rows)

if not profiled or cases(reference) != cases(profiled):
    raise SystemExit("Profiled and reference case sets differ or are empty")
expected = len(profiled) * int(sys.argv[2]) * int(sys.argv[3])
actual = len(list((out / "recordings").glob("*.rec")))
if actual != expected:
    raise SystemExit(f"Expected {expected} recordings, found {actual}")
PYTHON
for recording in "${recordings[@]}"; do
  "$CLI" hotspots "$recording" --top 15 > "${recording%.rec}.hotspots.txt"
  "$CLI" profile "$recording" 1 --bytes > "${recording%.rec}.profile.txt"
  python3 "$ROOT/benchmarks/analysis/validate_instructive_listing.py" "${recording%.rec}.profile.txt"
done

echo "Profiling artifacts: $OUT"

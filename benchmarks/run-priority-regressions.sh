#!/usr/bin/env bash
# Opt-in longer comparison. Run on an otherwise idle runner; preserve raw JSON.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/benchmarks/results/priority-regressions}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
BASE=01d5612ab08b649abbd8896ad307b5ddd6407e1a
if [[ -n "$(git -C "$ROOT" status --porcelain --untracked-files=no)" ]]; then
  echo 'Commit or stash tracked local modifications before comparing a named revision.' >&2
  exit 1
fi
git -C "$ROOT" cat-file -e "$BASE^{commit}"
git -C "$ROOT" rev-parse HEAD > "$OUT/candidate-sha.txt"
printf '%s\n' "$BASE" > "$OUT/baseline-sha.txt"
java -version > "$OUT/java-version.txt" 2>&1
uname -a > "$OUT/host.txt"
if command -v lscpu >/dev/null; then lscpu >> "$OUT/host.txt" || true; fi
BASE_TREE="$(mktemp -d)"
cleanup() {
  git -C "$ROOT" worktree remove --force "$BASE_TREE" || true
}
trap cleanup EXIT
git -C "$ROOT" worktree add --detach "$BASE_TREE" "$BASE"
(cd "$BASE_TREE" && ./gradlew :benchmarks:jmhJar)
(cd "$ROOT" && ./gradlew :benchmarks:jmhJar)
jar_for() {
  local dir="$1"; local -a jars
  shopt -s nullglob
  jars=("$dir"/benchmarks/build/libs/*-jmh.jar)
  if [[ ${#jars[@]} -ne 1 ]]; then
    echo "Expected exactly one JMH JAR in $dir" >&2
    return 1
  fi
  printf '%s\n' "${jars[0]}"
}
BASE_JAR="$(jar_for "$BASE_TREE")"
CANDIDATE_JAR="$(jar_for "$ROOT")"
COMMON=(-bm sample -tu ns -t 4 -f 3 -wi 3 -i 5 -w 2s -r 2s -jvmArgs '-Xms512m -Xmx512m' -prof gc -foe true -rf json)
PATTERN='.*AdmissionPathBenchmark\.(boundUnique|boundComposite)$'
java -jar "$BASE_JAR" "$PATTERN" "${COMMON[@]}" -rff "$OUT/baseline.json" | tee "$OUT/baseline.log"
java -jar "$CANDIDATE_JAR" "$PATTERN" "${COMMON[@]}" -rff "$OUT/candidate.json" | tee "$OUT/candidate.log"
java -jar "$CANDIDATE_JAR" '.*ContentionTuningBenchmark.composite$' "${COMMON[@]}" \
  -rff "$OUT/composite-spins.json" | tee "$OUT/composite-spins.log"
java -jar "$CANDIDATE_JAR" '.*EscrowBurstBenchmark.twoAggregates$' "${COMMON[@]}" \
  -rff "$OUT/escrow-burst.json" | tee "$OUT/escrow-burst.log"
java -jar "$CANDIDATE_JAR" '.*SketchTuningBenchmark.*' -bm avgt -tu ns -t 1 -f 3 -wi 3 -i 5 -w 2s -r 2s \
  -jvmArgs '-Xms512m -Xmx512m' -prof gc -foe true -rf json \
  -rff "$OUT/sketch-depth.json" | tee "$OUT/sketch-depth.log"
# Event counters MUST be examined alongside each duration/throughput result.
# Keep this opt-in diagnostic workflow separate from correctness gates.

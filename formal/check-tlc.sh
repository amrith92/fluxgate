#!/usr/bin/env bash
# Usage: bash formal/check-tlc.sh /absolute/path/tla2tools.jar [evidence-dir]
set -euo pipefail
jar=$(realpath "$1")
evidence=$(realpath -m "${2:-formal/evidence}")
mkdir -p "$evidence"
cd "$(dirname "$0")/tla"
meta=$(mktemp -d)
trap 'rm -rf "$meta"' EXIT
run() {
    local module=$1 config=$2 expected=$3
    local log="$evidence/$config.log"
    local status=0
    java -XX:+UseParallelGC -Xmx2g -jar "$jar" -workers 2 \
        -metadir "$meta/$config" -config "$config.cfg" "$module.tla" \
        > "$log" 2>&1 || status=$?
    cat "$log"
    if [[ "$expected" == success ]]; then
        test "$status" -eq 0
        grep -Fq "Model checking completed. No error has been found." "$log"
    else
        test "$status" -ne 0
        grep -Fq "Invariant $expected is violated." "$log"
    fi
}
run Composition Composition success
run Escrow Escrow success
run Composition CompositionBroken AtomicDecision
run Escrow EscrowBrokenTransfer LocalConservation
run Escrow EscrowBrokenIsolation RegionalEntitlement
run EscrowGate EscrowGate success
run EscrowGate EscrowGateBrokenDrain Conservation
run EscrowGate EscrowGateBrokenPublish Conservation
run Incremental Incremental success
run Incremental IncrementalBrokenDrain Conservation
run Incremental IncrementalBrokenRefund Conservation

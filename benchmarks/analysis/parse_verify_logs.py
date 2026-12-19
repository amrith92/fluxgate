#!/usr/bin/env python3
"""
Parse existing out_*.log files in benchmarks/results and produce verify_<seed>.json files
with fields: seed, promotionPrecision, meanTierBRelativeError, promoted, topK, heapUsedBytes, topKList

This lets the driver pick up structured verification results without re-running JMH.
"""
import argparse
import re
import json
from pathlib import Path

verify_line_re = re.compile(r'(?:ratebraid|fluxgate)\.benchmark\.verify,.*promotionPrecision=([^,]+),meanTierBRelativeError=([^,]+),promoted=([^,]+),topK=([^\s]+)')
heap_re = re.compile(r'heapUsedBytes=(\d+)')
topk_re = re.compile(r'(?:Ratebraid|FluxGate)LimiterBenchmark: top-\d+ ground-truth keys: \{([^}]*)\}')

def parse_verify_log(out):
    text = out.read_text()
    # get seed from log parameters line if possible
    seed_match = re.search(r'Parameters: .*seed = (\d+)', text)
    seed = None
    if seed_match:
        seed = seed_match.group(1)
    else:
        # fallback to filename
        seed = out.stem.removeprefix("out_")
        tagged = re.fullmatch(r"s(\d+)_t\d+_sh\d+_k\d+", seed)
        if tagged:
            seed = tagged.group(1)

    # find last heap line
    heap_lines = heap_re.findall(text)
    heap = int(heap_lines[-1]) if heap_lines else 0

    # find last verify line
    verify_matches = verify_line_re.findall(text)
    if verify_matches:
        vp = verify_matches[-1]
        promotionPrecision = float(vp[0])
        meanTierBRelativeError = float(vp[1])
        promoted = int(vp[2])
        topK = int(vp[3])
    else:
        promotionPrecision = None
        meanTierBRelativeError = None
        promoted = None
        topK = None

    # parse topKList if present (last occurrence)
    topk_matches = topk_re.findall(text)
    topk_list = {}
    if topk_matches:
        last = topk_matches[-1]
        # last is like '9955=806, 562=802, ...'
        pairs = [p.strip() for p in last.split(',') if '=' in p]
        for p in pairs:
            k, v = p.split('=')
            try:
                topk_list[int(k.strip())] = int(v.strip())
            except Exception:
                pass

    out_json = {
        'seed': seed,
        'promotionPrecision': promotionPrecision,
        'meanTierBRelativeError': meanTierBRelativeError,
        'promoted': promoted,
        'topK': topK,
        'heapUsedBytes': heap,
        'topKList': topk_list,
    }
    return out_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if (args.log is None) != (args.output is None):
        parser.error("--log and --output must be provided together")
    if args.log is not None:
        parsed = parse_verify_log(args.log)
        if parsed["promotionPrecision"] is None:
            parser.error("no verification marker in requested log")
        args.output.write_text(json.dumps(parsed))
        print("Wrote", args.output)
        return
    results = Path("benchmarks") / "results"
    if not results.exists():
        parser.error(f"No results directory found: {results}")
    for out in sorted(results.glob("out_*.log")):
        parsed = parse_verify_log(out)
        out_path = results / f"verify_{parsed['seed']}.json"
        out_path.write_text(json.dumps(parsed))
        print("Wrote", out_path)


if __name__ == "__main__":
    main()


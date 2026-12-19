#!/usr/bin/env python3
"""Exercise driver recovery with historical and new JMH log markers."""
import csv
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class VerifyDriverTest(unittest.TestCase):
    def test_historical_and_current_markers_recover_exact_run(self):
        source = Path(__file__).resolve().parents[1]
        for marker, class_name in [("fluxgate", "FluxGate"), ("ratebraid", "Ratebraid")]:
            with self.subTest(marker=marker), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                benchmarks = root / "benchmarks"
                (benchmarks / "analysis").mkdir(parents=True)
                shutil.copy2(source / "run-verify.sh", benchmarks)
                for name in ("parse_verify_logs.py", "parse_jmh.py", "export_verify.py"):
                    shutil.copy2(source / "analysis" / name, benchmarks / "analysis")
                jar = root / "historical-jmh.jar"
                jar.touch()
                java = root / "java"
                java.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
args = sys.argv[1:]
threads = int(args[args.index('-t') + 1])
Path(args[args.index('-rff') + 1]).write_text('[]')
print('Parameters: seed = 123')
print(f"{os.environ['CLASS_NAME']}LimiterBenchmark: top-1 ground-truth keys: {{5={threads}}}")
print(f"{os.environ['MARKER']}.benchmark.verify,promotionPrecision=0.9,meanTierBRelativeError=0.01,promoted={threads},topK=1")
print('heapUsedBytes=12345')
''')
                java.chmod(0o755)
                env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ["PATH"],
                           MARKER=marker, CLASS_NAME=class_name, JMH_JAR=str(jar))
                subprocess.run(["bash", str(benchmarks / "run-verify.sh"), "--mode", "tail", "--seeds", "123"],
                               cwd=root, env=env, check=True, capture_output=True, text=True)
                results = benchmarks / "results"
                for threads in (16, 32):
                    recovered = json.loads((results / f"verify_s123_t{threads}_sh128_k10000.json").read_text())
                    self.assertEqual(threads, recovered["promoted"])
                    self.assertEqual({"5": threads}, recovered["topKList"])
                with (results / "verify_summary.csv").open() as handle:
                    rows = list(csv.DictReader(handle))
                self.assertEqual(["16", "32"], [row["promoted"] for row in rows])
                self.assertEqual(["0.9", "0.9"], [row["promotionPrecision"] for row in rows])


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Validate sampled instruction output from the pinned Instructive CLI."""
import argparse
from pathlib import Path
import re

# Upstream ProfileListing prints an offset, raw bytes (--bytes), decoded mnemonic
# and operands, positive sample count, percentage, and optional interpreter note.
HEADER = re.compile(r"^\s+offset\s+bytes\s+instruction\b.*\bcount\s+%\s*$")
ROW = re.compile(r"^\s+\+0x[0-9a-fA-F]+\s+(?:[0-9a-fA-F]{2}\s+)+\S.*?\s+"
                 r"([1-9][0-9]*)\s+[0-9]+\.[0-9]{2}%(?:\s+\(!\) interpreter call)?\s*$")


def has_sampled_instruction(report):
    header_seen = False
    for line in report.splitlines():
        if HEADER.fullmatch(line):
            header_seen = True
        elif header_seen and ROW.fullmatch(line):
            return True
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("listing", type=Path)
    args = parser.parse_args()
    if not has_sampled_instruction(args.listing.read_text()):
        parser.exit(1, f"No decoded instruction with positive samples in {args.listing}\n")


if __name__ == "__main__":
    main()

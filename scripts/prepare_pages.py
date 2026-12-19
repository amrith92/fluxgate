#!/usr/bin/env python3
"""Stage repository Markdown as a complete Jekyll Pages source tree."""

from __future__ import annotations

import argparse
import json
import re
import shutil
from pathlib import Path

FRONT_MATTER = re.compile(r"\A---\s*\n.*?\n---\s*\n", re.DOTALL)
HEADING = re.compile(r"^#\s+(.+?)\s*$", re.MULTILINE)


def page_title(path: Path, text: str) -> str:
    heading = HEADING.search(text)
    if heading:
        return heading.group(1).strip()
    return path.stem.replace("-", " ").replace("_", " ").title()


def stage(source: Path, destination: Path) -> None:
    source = source.resolve()
    destination = destination.resolve()
    if (
            source == destination
            or source in destination.parents
            or destination in source.parents
    ):
        raise ValueError("source and destination must not contain each other")
    if not source.is_dir():
        raise FileNotFoundError(source)

    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir(parents=True)

    markdown_count = 0
    for path in sorted(source.rglob("*")):
        if path.is_dir():
            continue
        relative = path.relative_to(source)
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if path.suffix.lower() not in {".md", ".markdown"}:
            shutil.copy2(path, target)
            continue

        text = path.read_text(encoding="utf-8")
        if not FRONT_MATTER.match(text):
            title = json.dumps(page_title(path, text), ensure_ascii=False)
            text = f"---\nlayout: default\ntitle: {title}\n---\n\n{text}"
        target.write_text(text, encoding="utf-8")
        markdown_count += 1

    if markdown_count == 0 or not (destination / "index.md").is_file():
        raise RuntimeError("staged site must contain index.md and at least one Markdown page")
    print(f"Staged {markdown_count} Markdown pages in {destination}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--destination", type=Path, required=True)
    args = parser.parse_args()
    stage(args.source, args.destination)


if __name__ == "__main__":
    main()

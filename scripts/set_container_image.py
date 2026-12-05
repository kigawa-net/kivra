#!/usr/bin/env python3
"""Set the image of the first container in a Kubernetes manifest, without PyYAML.

The deploy workflow used to call `yq`, which is not guaranteed on the Forgejo runner. This walks the
YAML text instead: it finds the `containers:` key (not `initContainers:`) and replaces the first
`image:` below it. The manifests are simple Deployments, so the text walk is enough; anything else
fails loudly instead of guessing.
"""

from __future__ import annotations

import re
import sys

_CONTAINERS = re.compile(r"^(?P<indent>\s*)containers:\s*$")
_IMAGE = re.compile(r"^(?P<indent>\s*)image:\s*\S+\s*$")


def set_container_image(text: str, image: str) -> str:
    """Return `text` with the first container's image replaced by `image`."""
    lines = text.splitlines(keepends=True)
    in_containers = False
    for i, line in enumerate(lines):
        if _CONTAINERS.match(line):
            in_containers = True
            continue
        if in_containers:
            match = _IMAGE.match(line)
            if match:
                lines[i] = f"{match.group('indent')}image: {image}\n"
                return "".join(lines)
    raise ValueError("containers[0].image not found")


def main(argv: list[str]) -> int:
    if len(argv) != 3:
        print(f"usage: {argv[0]} <manifest> <image>", file=sys.stderr)
        return 2
    path, image = argv[1], argv[2]
    with open(path, encoding="utf-8") as handle:
        original = handle.read()
    updated = set_container_image(original, image)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(updated)
    print(f"updated {path}: containers[0].image={image}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))

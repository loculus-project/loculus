from __future__ import annotations

import subprocess  # noqa: S404
import sys
from pathlib import Path


def preprocess(preprocessing_config: Path) -> None:
    # Same binary as the api container, so the checkpoint's serialization version matches
    subprocess.run(  # noqa: S603
        ["/usr/local/bin/silo", "preprocessing", f"--preprocessing-config={preprocessing_config}"],
        check=True,
    )


if __name__ == "__main__":
    preprocess(Path(sys.argv[1]))

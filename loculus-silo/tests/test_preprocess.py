from __future__ import annotations

from pathlib import Path
from unittest.mock import patch

from silo_import.preprocess import preprocess


def test_preprocess_runs_silo_binary(tmp_path: Path) -> None:
    preprocessing_config = tmp_path / "preprocessing_config.yaml"

    with patch("silo_import.preprocess.subprocess.run") as run:
        preprocess(preprocessing_config)

    run.assert_called_once_with(
        [
            "/usr/local/bin/silo",
            "preprocessing",
            f"--preprocessing-config={preprocessing_config}",
        ],
        check=True,
    )

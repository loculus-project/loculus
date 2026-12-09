from __future__ import annotations

import json
import os
from dataclasses import dataclass, field
from pathlib import Path

MetadataField = str
HierarchicalServiceUrl = str


@dataclass(frozen=True)
class ImporterConfig:
    backend_base_url: str
    lineage_definitions: dict[str, dict[int, str]] | None
    hard_refresh_interval: int
    poll_interval: int
    preprocessing_timeout: int
    root_dir: Path
    preprocessing_config: Path
    hierarchical_filters: dict[MetadataField, HierarchicalServiceUrl] | None = None
    incremental: bool = False
    keycloak_token_url: str | None = None
    keycloak_username: str | None = None
    keycloak_password: str | None = field(default=None, repr=False)

    @classmethod
    def from_env(cls) -> ImporterConfig:
        env = os.environ
        backend_base_url = env.get("BACKEND_BASE_URL")
        if not backend_base_url:
            msg = "BACKEND_BASE_URL environment variable is required"
            raise RuntimeError(msg)

        lineage_definitions_raw = env.get("LINEAGE_DEFINITIONS")
        lineage_definitions: dict[str, dict[int, str]] | None = None
        if lineage_definitions_raw:
            try:  # ruff:ignore[too-many-statements-in-try-clause]
                data = json.loads(lineage_definitions_raw)
                lineage_definitions = {}
                for key, value in data.items():
                    if isinstance(value, dict):
                        lineage_definitions[key] = {int(k): v for k, v in value.items()}
                    else:
                        msg = (
                            f"Each item in LINEAGE_DEFINITIONS must be a dictionary, "
                            f"received: {lineage_definitions_raw}"
                        )
                        raise TypeError(msg)

            except json.JSONDecodeError as exc:
                msg = "LINEAGE_DEFINITIONS must be valid JSON"
                raise RuntimeError(msg) from exc
            except TypeError as exc:
                raise RuntimeError(str(exc)) from exc

        hierarchical_filters = _parse_hierarchical_filters(env.get("HIERARCHICAL_FILTERS"))

        hard_refresh_interval = int(env.get("HARD_REFRESH_INTERVAL", "3600"))
        poll_interval = int(env.get("IMPORT_POLL_INTERVAL_SECONDS", "30"))
        preprocessing_timeout = int(env.get("PREPROCESSING_TIMEOUT_SECONDS", "3600"))
        root_raw = env.get("ROOT_DIR")
        root_dir = Path(root_raw).resolve() if root_raw else Path("/")
        preprocessing_config = Path(
            env.get("PREPROCESSING_CONFIG", "/app/preprocessing_config.yaml")
        )

        return cls(
            backend_base_url=backend_base_url.rstrip("/"),
            lineage_definitions=lineage_definitions,
            hard_refresh_interval=hard_refresh_interval,
            poll_interval=poll_interval,
            preprocessing_timeout=preprocessing_timeout,
            root_dir=root_dir,
            preprocessing_config=preprocessing_config,
            hierarchical_filters=hierarchical_filters,
            incremental=env.get("IMPORT_INCREMENTAL", "").lower() == "true",
            keycloak_token_url=env.get("KEYCLOAK_TOKEN_URL"),
            keycloak_username=env.get("KEYCLOAK_USERNAME"),
            keycloak_password=env.get("KEYCLOAK_PASSWORD"),
        )

    @property
    def released_data_endpoint(self) -> str:
        return f"{self.backend_base_url}/get-released-data?compression=zstd"

    @property
    def released_data_changes_endpoint(self) -> str:
        return f"{self.backend_base_url}/get-released-data-changes?compression=zstd"


def _parse_hierarchical_filters(
    raw: str | None,
) -> dict[MetadataField, HierarchicalServiceUrl] | None:
    if not raw:
        return None

    try:
        data = json.loads(raw)
    except json.JSONDecodeError as exc:
        msg = "HIERARCHICAL_FILTERS must be valid JSON"
        raise RuntimeError(msg) from exc

    if not isinstance(data, dict):
        msg = f"HIERARCHICAL_FILTERS must be a JSON object, got: {raw}"
        raise TypeError(msg)

    return data or None

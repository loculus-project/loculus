import json
import logging
import os
import traceback
import uuid
from collections.abc import Iterator
from http import HTTPMethod
from typing import Any

import orjson
import requests

from .config import Config
from .loculus_models import Group, GroupDetails
from .raw_reads_files import canonical_raw_reads_extension, raw_reads_format

logger = logging.getLogger(__name__)


def backend_url(config: Config) -> str:
    """Right strip the URL to remove trailing slashes"""
    return f"{config.backend_url.rstrip('/')}"


def organism_url(config: Config, organism: str) -> str:
    return f"{backend_url(config)}/{organism.strip('/')}"


def get_jwt(config: Config) -> str:
    """Get a JWT token for the given username and password"""

    external_metadata_updater_password = os.getenv("EXTERNAL_METADATA_UPDATER_PASSWORD")
    if not external_metadata_updater_password:
        external_metadata_updater_password = config.password.get_secret_value()

    data = {
        "username": config.username,
        "password": external_metadata_updater_password,
        "grant_type": "password",
        "client_id": config.keycloak_client_id,
    }
    headers = {"Content-Type": "application/x-www-form-urlencoded"}

    keycloak_token_url = config.keycloak_token_url

    response = requests.post(keycloak_token_url, data=data, headers=headers, timeout=60)
    response.raise_for_status()

    jwt_keycloak = response.json()
    return jwt_keycloak["access_token"]


def make_request(
    method: HTTPMethod,
    url: str,
    config: Config,
    headers: dict[str, str] | None = None,
    params: dict[str, Any] | None = None,
    files: dict[str, Any] | None = None,
    json_body: dict[str, Any] | None = None,
    data: str | None = None,
    auth: bool = True,
) -> requests.Response:
    """Generic request function to handle repetitive tasks like fetching JWT and setting headers."""
    if headers is None:
        headers = {}
    if auth:
        jwt = get_jwt(config)
        headers["Authorization"] = f"Bearer {jwt}"

    match method:
        case HTTPMethod.GET:
            response = requests.get(url, headers=headers, params=params, timeout=60)
        case HTTPMethod.POST:
            if files:
                headers.pop("Content-Type")  # Remove content-type for multipart/form-data
                response = requests.post(url, headers=headers, files=files, data=params, timeout=60)
            else:
                response = requests.post(
                    url, headers=headers, json=json_body, params=params, data=data, timeout=60
                )
        case _:
            msg = f"Unsupported HTTP method: {method}"
            raise ValueError(msg)

    if not response.ok:
        msg = f"Error: {response.status_code} - {response.text}"
        raise requests.exceptions.HTTPError(msg)

    return response


def submit_external_metadata(
    external_metadata: list[dict[str, Any]],
    config: Config,
    organism: str,
) -> requests.Response:
    """Submit metadata to Loculus.
    Each entry is sent as one NDJSON line. Entries without a `version` are accession-scoped,
    i.e. apply to all versions of the accession."""
    logger.debug(
        f"Submitting external metadata for organism: {organism}, metadata: {external_metadata}"
    )
    endpoint: str = "submit-external-metadata"
    loculus_organism = config.enaOrganisms[organism].loculusOrganism or organism

    url = f"{organism_url(config, loculus_organism)}/{endpoint}"
    params = {
        "externalMetadataUpdater": "ena",
    }

    headers = {
        "accept": "*/*",
        "Content-Type": "application/x-ndjson",
    }

    data = "\n".join(json.dumps(entry) for entry in external_metadata)

    response = make_request(HTTPMethod.POST, url, config, data=data, headers=headers, params=params)

    if not response.ok:
        msg = f"External metadata submission failed with: {response.status_code} - {response.text}"
        logger.error(msg)
        raise requests.exceptions.HTTPError(msg)

    logger.debug(
        "External metadata submitted successfully for "
        f"organism: {organism}, metadata: {external_metadata}"
    )

    return response


def get_group_info(config: Config, group_id: int) -> Group:
    """Get group info given id"""

    try:
        group_id = int(group_id)
    except ValueError as e:
        msg = f"Invalid group_id: {group_id}. It must be an integer."
        logger.error(msg)
        raise ValueError(msg) from e

    url = f"{backend_url(config)}/groups/{group_id}"

    headers = {"Content-Type": "application/json"}

    try:
        response = make_request(HTTPMethod.GET, url, config, headers=headers, auth=False)
    except requests.exceptions.HTTPError as err:
        logger.error(f"Error fetching group info for {group_id} from Loculus: {err}")
        raise requests.exceptions.HTTPError from err
    # response.json() returns python dict
    return GroupDetails.model_validate(response.json()).group


def get_address(config: Config, center_name: str, group_id: int) -> str | None:
    try:
        group_details = get_group_info(config, group_id)
    except Exception as e:
        logger.error(f"Failed to fetch group info for groupId={group_id}\n{traceback.format_exc()}")
        msg = f"Failed to fetch group info from Loculus for group: {group_id}, {e}"
        raise RuntimeError(msg) from e
    address = group_details.address
    address_list = [
        center_name,  # corresponds to Loculus' "Institution" group field
        address.city,
        address.state,
        address.country,
    ]
    address_string = ", ".join([x for x in address_list if x])
    logger.debug("Created address from group_info")
    return address_string


def fetch_released_entries(config: Config, organism: str) -> Iterator[dict[str, Any]]:
    """Get sequences that are ready for release"""

    request_id = str(uuid.uuid4())
    url = f"{organism_url(config, organism)}/get-released-data"

    headers = {
        "Content-Type": "application/json",
        "X-Request-ID": request_id,
    }
    logger.info(f"Fetching released data from {url} with request id {request_id}")

    with requests.get(
        url, headers=headers, timeout=config.get_released_data_timeout_seconds, stream=True
    ) as response:
        response.raise_for_status()
        for line_no, line in enumerate(response.iter_lines(chunk_size=65536), start=1):
            if not line:
                continue

            try:
                full_json = orjson.loads(line)
            except orjson.JSONDecodeError as e:
                head = line[:200]
                tail = line[-200:] if len(line) > 200 else line  # noqa: PLR2004

                error_msg = (
                    f"Invalid NDJSON from {url}\n"
                    f"request_id={request_id}\n"
                    f"line={line_no}\n"
                    f"bytes={len(line)}\n"
                    f"json_error={e}\n"
                    f"head={head!r}\n"
                    f"tail={tail!r}"
                )

                logger.error(error_msg)
                raise RuntimeError(error_msg) from e

            yield {
                k: v
                for k, v in full_json.items()
                if k in {"metadata", "unalignedNucleotideSequences"}
            }


def fetch_ena_submission_candidates(config: Config, organism: str) -> dict[str, dict[str, Any]]:
    """Get all sequences that can be submitted to ENA, by accession version"""
    url = f"{backend_url(config)}/admin/get-ena-submission-candidates"
    size = 100

    candidates: dict[str, dict[str, Any]] = {}
    page = 0
    while True:
        params = {"organism": organism, "page": page, "size": size}
        response = make_request(HTTPMethod.GET, url, config, params=params).json()
        candidates.update(response["entries"])
        page += 1
        if page * size >= response["totalCount"]:
            return candidates


def download_file(url: str, path: str, timeout: float) -> None:
    """
    Stream the contents of `url` into `path`.

    For raw reads the url points at the backend's
    `/files/get/{accession}/{version}/{fileCategory}/{fileName}` endpoint, which responds
    with a 307 redirect to a pre-signed S3 URL - requests follows the redirect automatically
    and drops the Authorization header once the redirect target's host differs from the
    backend's.
    """
    with requests.get(url, stream=True, timeout=timeout) as response:
        response.raise_for_status()
        # 1 MiB balances syscall/loop overhead against per-download memory;
        # throughput is S3-bound above a few hundred KiB.
        chunk_size = 1 << 20
        with open(path, "wb") as f:
            f.writelines(response.iter_content(chunk_size=chunk_size))


def download_raw_reads_files(
    config: Config, metadata: dict[str, Any], accession: str, dir: str
) -> list[str]:
    """
    Download the raw read files listed under the `rawreads` metadata field to local disk
    and return their paths.

    `rawreads` is a JSON-encoded string of the form
    '[{"fileId": ..., "name": ..., "url": ...}, ...]'.
    """
    raw_reads = metadata.get(config.raw_reads_metadata_field)
    if not raw_reads:
        msg = f"No rawreads files found in metadata for accession {accession}"
        raise RuntimeError(msg)
    files = json.loads(raw_reads)

    try:
        raw_reads_format([entry["name"] for entry in files])
    except ValueError as e:
        raise RuntimeError(str(e)) from e
    paths = []
    for file_entry in files:
        # Use the fileId to avoid any potential security issues as name is supplied by the user
        file_name = os.path.basename(file_entry["fileId"])
        if file_name in {"", ".", ".."} or any(c in file_name for c in "\t\r\n\0"):
            msg = f"Invalid raw read fileId for accession {accession}"
            raise RuntimeError(msg)
        file_extension = canonical_raw_reads_extension(file_entry["name"])
        paths.append(os.path.join(dir, file_name + file_extension))
    if len(set(paths)) != len(paths):
        msg = f"Raw read files for accession {accession} resolve to duplicate local paths"
        raise RuntimeError(msg)

    os.makedirs(dir, exist_ok=True)
    for file_entry, file_path in zip(files, paths, strict=True):
        logger.info(
            f"Starting download of {file_entry['name']} to {file_path} for accession {accession}"
        )
        download_file(file_entry["url"], file_path, config.s3_request_timeout_seconds)
    return paths

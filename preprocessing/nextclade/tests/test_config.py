# ruff: noqa: S101

from unittest import mock

import pytest
import requests

from loculus_preprocessing.config import load_ncbi_accession_allow_list

ALLOW_LIST_URL = "https://example.com/allow_list.tsv"


def test_load_ncbi_accession_allow_list() -> None:
    tsv = "organism\taccession\tgroup_id\nrsv-a\tPP_004A07W\t556\nmpox\t PP_0085NYX \t2839\n\t\t\n"
    with mock.patch("loculus_preprocessing.config.requests.get") as mock_get:
        mock_get.return_value = mock.MagicMock(text=tsv)
        allow_list = load_ncbi_accession_allow_list(ALLOW_LIST_URL)
    assert allow_list == frozenset({"PP_004A07W", "PP_0085NYX"})


@pytest.mark.parametrize(
    ("response", "expected_error"),
    [
        (mock.MagicMock(text="loculus_accession\nPP_004A07W\n"), "must contain column 'accession'"),
        (mock.MagicMock(text=""), "must contain column 'accession'"),
        (requests.exceptions.ConnectionError(), "Failed to download"),
    ],
)
def test_load_ncbi_accession_allow_list_fails_loudly(response, expected_error: str) -> None:
    with mock.patch("loculus_preprocessing.config.requests.get") as mock_get:
        if isinstance(response, Exception):
            mock_get.side_effect = response
        else:
            mock_get.return_value = response
        with pytest.raises(RuntimeError, match=expected_error):
            load_ncbi_accession_allow_list(ALLOW_LIST_URL)

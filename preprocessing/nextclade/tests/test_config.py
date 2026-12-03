# ruff: noqa: S101

from unittest import mock

import pytest
import requests

from loculus_preprocessing.config import load_ncbi_accession_allow_list

ALLOW_LIST_URL = "https://example.com/allow_list.tsv"


def test_load_ncbi_accession_allow_list() -> None:
    tsv = (
        "organism\taccession\tversion\tbiosampleAccession\tinsdcRawReadsAccession\n"
        "rsv-a\tPP_004A07W\t1\tSAMN12345678\tSRR27477368\n"
        "rsv-a\tPP_004A07W\t2\tSAMN12345678\tsrr27477368, SRR27477369\n"
        "mpox\t PP_0085NYX \t1\t\tSRR27477370\n"
        "mpox\tPP_00ABCDE\t1\t\t\n"
        "\t\t\t\t\n"
    )
    with mock.patch("loculus_preprocessing.config.requests.get") as mock_get:
        mock_get.return_value = mock.MagicMock(text=tsv)
        allow_list = load_ncbi_accession_allow_list(ALLOW_LIST_URL)
    assert allow_list == {
        "PP_004A07W": frozenset({"SAMN12345678", "SRR27477368", "SRR27477369"}),
        "PP_0085NYX": frozenset({"SRR27477370"}),
        "PP_00ABCDE": frozenset(),
    }


@pytest.mark.parametrize(
    ("response", "expected_error"),
    [
        (
            mock.MagicMock(text="loculus_accession\tbiosampleAccession\tinsdcRawReadsAccession\n"),
            "must contain columns",
        ),
        (mock.MagicMock(text="accession\nPP_004A07W\n"), "must contain columns"),
        (mock.MagicMock(text=""), "must contain columns"),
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

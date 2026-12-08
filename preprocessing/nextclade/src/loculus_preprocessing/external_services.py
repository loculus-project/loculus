import io
import logging
import re
import urllib.parse
import xml.etree.ElementTree as ET
from collections import OrderedDict
from dataclasses import dataclass, field
from enum import StrEnum
from http import HTTPStatus

import requests
from pydantic import BaseModel, Field, RootModel, ValidationError
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

from loculus_preprocessing.datatypes import (
    AccessionVersion,
    AnnotationSource,
    AnnotationSourceType,
    FileCategory,
    FileIdAndNameAndReadUrl,
    ProcessingAnnotation,
    RawProcessingResult,
    _internal_error_message,
    processing_error,
    raw_internal_error,
)

logger = logging.getLogger(__name__)


def create_retrying_session(retries: int = 5) -> requests.Session:
    """Session that retries connection errors, read timeouts, 429 and selected 5xx responses
    with exponential backoff. Only idempotent methods (e.g. GET, PUT) are retried."""
    session = requests.Session()
    retry = Retry(total=retries, backoff_factor=1, status_forcelist=[429, 500, 502, 503, 504])
    adapter = HTTPAdapter(max_retries=retry)
    session.mount("http://", adapter)
    session.mount("https://", adapter)
    return session


class RequestCache:
    """Class for caching requests to external services during preprocessing.

    Keys are the fully formatted URLs that have already been used to make sucessful requests.
    Values are requests.Response as they were returned by the service.
    """

    def __init__(self, max_size: int, retries=5) -> None:
        self.cache: OrderedDict[str, requests.Response] = OrderedDict()
        self.max_size = max_size
        self.session = create_retrying_session(retries)

    def get(self, url: str) -> requests.Response | None:
        if url in self.cache:
            self.cache.move_to_end(url)
            return self.cache[url]
        return None

    def set(self, url: str, response: requests.Response) -> None:
        self.cache[url] = response
        self.cache.move_to_end(url)

        if len(self.cache) > self.max_size:
            self.cache.popitem(last=False)

    def get_or_fetch(self, url: str, timeout: int = 15) -> requests.Response:
        """
        Check if `url` already exists in the cache and return the cached Response if it does.

        If `url` is not in the cache, make the actual request (with timeout and retries).
        Add the Response to the cache (if status code in the 200s), and return the Response.

        The caller should wrap this in a try/except block and handle errors.
        """
        response = self.get(url)
        if response is None:
            response = self.session.get(url, timeout=timeout)
            if 200 <= response.status_code < 300:  # noqa: PLR2004
                self.set(url, response)
        return response

    def clear(self) -> None:
        self.cache.clear()


TAXONOMY_BROWSER_URL = "https://www.ncbi.nlm.nih.gov/datasets/taxonomy/"


class Taxon(BaseModel):
    """Subset of `Taxon` in the taxonomy service"""

    tax_id: int
    scientific_name: str | None = None
    common_name: str | None = None
    depth: int


class TaxonomyResponse(RootModel[Taxon | list[Taxon]]):
    def taxa(self) -> list[Taxon]:
        # Lookup by taxon ID always return single taxon, scientific_name can map to multiple
        return self.root if isinstance(self.root, list) else [self.root]


class TaxonomyServiceError(Exception):
    """The taxonomy service is not configured, unreachable, or returned an unexpected response."""


def lookup_failed(message: str, error_if_failed: bool) -> RawProcessingResult:
    if error_if_failed:
        return RawProcessingResult(errors=[message])
    return RawProcessingResult(warnings=[message])


def ambiguous_host_warning(host: str, selected: Taxon, taxa: list[Taxon]) -> str:
    taxa = [selected] + [t for t in taxa if t.tax_id != selected.tax_id]
    ids = ", ".join([str(t.tax_id) for t in taxa[:5]])
    if len(taxa) > 5:  # noqa: PLR2004
        ids += "..."
    return (
        f"'{host}' matches {len(taxa)} taxa ({ids}). Taxon will be set to the most general one: "
        f"{selected.tax_id}. To use a different taxon, enter its taxon ID in the `host` "
        f"field instead. You can look up taxon IDs in NCBI taxonomy ({TAXONOMY_BROWSER_URL})."
    )


taxonomy_cache = RequestCache(max_size=1024)


class TaxonomyService:
    def __init__(self, taxonomy_service_url: str | None):
        self.taxonomy_service_url = taxonomy_service_url

    def _get(self, path: str) -> list[Taxon]:
        """GET `path` from the taxonomy service and return the taxa in the response.

        Returns an empty list if the service responds with 404 or 422 (invalid user input).
        Raises TaxonomyServiceError on any other non-200 status.
        """
        if not self.taxonomy_service_url:
            msg = "taxonomy_service_url was not configured."
            raise TaxonomyServiceError(msg)

        url = f"{self.taxonomy_service_url.rstrip('/')}/{path.lstrip('/')}"
        try:
            response = taxonomy_cache.get_or_fetch(url)
        except requests.exceptions.RequestException as e:
            logger.error(f"Network error while fetching '{url}': {e}")
            msg = "Network error while contacting taxonomy service."
            raise TaxonomyServiceError(msg) from e

        if response.status_code in (requests.codes.not_found, requests.codes.unprocessable_entity):
            logger.warning(
                f"Taxonomy service returned {response.status_code} for '{url}': {response.text}"
            )
            return []
        if response.status_code != requests.codes.ok:
            logger.error(
                f"Taxonomy service returned unexpected status {response.status_code} "
                f"for '{url}': {response.text}"
            )
            msg = f"Taxonomy service returned unexpected status {response.status_code}."
            raise TaxonomyServiceError(msg)

        try:
            return TaxonomyResponse.model_validate(response.json()).taxa()
        except (requests.exceptions.JSONDecodeError, ValidationError) as e:
            logger.error(f"Unexpected response from taxonomy service for '{url}': {e}")
            msg = "Taxonomy service returned an unexpected response."
            raise TaxonomyServiceError(msg) from e

    def get_tax_id(self, unvalidated_host: str, error_if_failed: bool) -> RawProcessingResult:
        if unvalidated_host.isdigit():
            path = f"/taxa/{unvalidated_host}"
        else:
            path = "/taxa?" + urllib.parse.urlencode({"scientific_name": unvalidated_host})
        try:
            taxa = self._get(path)
        except TaxonomyServiceError as e:
            return raw_internal_error(str(e))

        # multiple taxa may share a scientific name - we select the most generic one
        taxon = min(taxa, key=lambda t: t.depth, default=None)
        if taxon is None:
            message = (
                f"'{unvalidated_host}' is not a recognized host. "
                "Please provide an NCBI taxon ID or scientific name. "
                f"Find valid hosts in NCBI Taxonomy ({TAXONOMY_BROWSER_URL}). "
                "NOTE: only scientific names (not synonyms) and taxon IDs are supported."
            )
            return lookup_failed(message, error_if_failed)

        return RawProcessingResult(
            datum=str(taxon.tax_id),
            warnings=[ambiguous_host_warning(unvalidated_host, taxon, taxa)]
            if len(taxa) > 1
            else [],
        )

    def get_scientific_name(self, tax_id: str, error_if_failed: bool) -> RawProcessingResult:
        try:
            taxa = self._get(f"/taxa/{tax_id}")
            if len(taxa) > 1:
                msg = f"Taxonomy service returned {len(taxa)} for taxon id '{tax_id}'."
                raise TaxonomyServiceError(msg)
        except TaxonomyServiceError as e:
            return raw_internal_error(str(e))

        if not taxa:
            return lookup_failed(f"Could not map '{tax_id}' to scientific name.", error_if_failed)
        taxon = taxa[0]
        if taxon.scientific_name is None:
            return raw_internal_error(f"'{tax_id}' is a valid taxon ID but has no scientific name.")
        return RawProcessingResult(datum=taxon.scientific_name)

    def get_common_name(self, tax_id: str) -> RawProcessingResult:
        try:
            taxa = self._get(f"/taxa/{tax_id}?find_common_name=true")
            if len(taxa) > 1:
                msg = f"Taxonomy service returned {len(taxa)} for taxon id '{tax_id}'."
                raise TaxonomyServiceError(msg)
        except TaxonomyServiceError as e:
            return raw_internal_error(str(e))

        if not taxa:
            return RawProcessingResult(warnings=[f"Could not map '{tax_id}' to common name."])
        taxon = taxa[0]
        if taxon.common_name is None:
            message = (
                "Taxonomy service indicated common name was found for "
                f"hostTaxonId '{tax_id}', but failed to return it."
            )
            return raw_internal_error(message)
        return RawProcessingResult(datum=taxon.common_name)


FileName = str


class UploadTarget(BaseModel):
    fileId: str  # noqa: N815
    url: str
    headers: dict[str, str] = Field(default_factory=dict)


class DerivedFilesRequest(BaseModel):
    categories: list[str]
    reference: dict[str, str]
    submitted: dict[str, str] = Field(default_factory=dict)
    uploads: list[UploadTarget]


class FileProcessingRequest(BaseModel):
    files: list[FileIdAndNameAndReadUrl]
    accessionVersion: str  # noqa: N815
    derivedFiles: DerivedFilesRequest | None = None  # noqa: N815


class Annotation(BaseModel):
    fileNames: list[FileName]  # noqa: N815
    message: str


class DerivedFile(BaseModel):
    category: str
    fileId: str  # noqa: N815
    name: str


class FileProcessingResponse(BaseModel):
    errors: list[Annotation] = Field(default_factory=list)
    warnings: list[Annotation] = Field(default_factory=list)
    derivedFiles: list[DerivedFile] = Field(default_factory=list)  # noqa: N815
    metrics: dict[str, int | float | None] = Field(default_factory=dict)


@dataclass
class FileProcessingResult:
    errors: list[ProcessingAnnotation]
    warnings: list[ProcessingAnnotation] = field(default_factory=list)
    derived_files: dict[FileCategory, list[FileIdAndNameAndReadUrl]] = field(default_factory=dict)
    metrics: dict[str, int | float | None] = field(default_factory=dict)


class FileProcessingService:
    def __init__(
        self,
        raw_reads_processing_service_url: str | None,
        timeout_seconds: int = 600,
    ):
        self.raw_reads_processing_service_url = raw_reads_processing_service_url
        self.timeout_seconds = timeout_seconds

    def process_files(
        self,
        files: dict[FileCategory, list[FileIdAndNameAndReadUrl]],
        accession_version: AccessionVersion,
        derived_files: DerivedFilesRequest | None = None,
    ) -> FileProcessingResult:
        """Validate raw reads; optionally derive files from them (failures there are warnings)."""
        errors, response = self._call(files, accession_version, derived_files)
        if response is None:
            return FileProcessingResult(errors=errors)
        derived: dict[FileCategory, list[FileIdAndNameAndReadUrl]] = {}
        for item in response.derivedFiles:
            derived.setdefault(FileCategory(item.category), []).append(
                FileIdAndNameAndReadUrl(fileId=item.fileId, name=item.name)
            )
        return FileProcessingResult(
            errors=errors,
            warnings=[
                self._annotation(w.fileNames, w.message, internal_error=False)
                for w in response.warnings
            ],
            derived_files=derived,
            metrics=response.metrics,
        )

    def _call(  # noqa: PLR0911
        self,
        files: dict[FileCategory, list[FileIdAndNameAndReadUrl]],
        accession_version: AccessionVersion,
        derived_files: DerivedFilesRequest | None,
    ) -> tuple[list[ProcessingAnnotation], FileProcessingResponse | None]:
        for category, file_list in files.items():
            if not file_list:
                continue
            if category != FileCategory.RAW_READS:
                message = (
                    f"File category '{category}' is enabled but not supported by preprocessing."
                )
                logger.warning(message)
                return [self._annotation([file.name for file in file_list], message)], None

        file_names = [file.name for file_list in files.values() for file in file_list]

        if not self.raw_reads_processing_service_url:
            return [
                self._annotation(file_names, "Raw reads processing service URL is not configured.")
            ], None

        payload = FileProcessingRequest(
            files=files[FileCategory.RAW_READS],
            accessionVersion=str(accession_version),
            derivedFiles=derived_files,
        )
        try:
            response = requests.post(
                f"{self.raw_reads_processing_service_url}/process-files",
                json=payload.model_dump(mode="json", exclude_none=True),
                timeout=self.timeout_seconds,
            )
            response.raise_for_status()
        except requests.exceptions.HTTPError as error:
            response = error.response
            if response is not None and response.status_code >= 500:  # noqa: PLR2004
                try:
                    detail = response.json().get("detail", response.text)
                except ValueError:
                    detail = response.text
                return [
                    self._annotation(file_names, f"Raw reads processing service failed: {detail}")
                ], None
            return [
                self._annotation(file_names, f"Raw reads processing service failed: {error}")
            ], None
        except requests.exceptions.RequestException as error:
            return [
                self._annotation(file_names, f"Raw reads processing request failed: {error}")
            ], None

        try:
            result = FileProcessingResponse.model_validate(response.json())
        except ValidationError as error:
            return [
                self._annotation(
                    file_names,
                    f"Raw reads processing service returned an invalid response: {error}",
                )
            ], None

        return [
            self._annotation(error.fileNames, error.message, internal_error=False)
            for error in result.errors
        ], result

    @staticmethod
    def _annotation(
        file_names: list[str], message: str, internal_error: bool = True
    ) -> ProcessingAnnotation:
        source = AnnotationSource(", ".join(file_names), AnnotationSourceType.FILE)
        if not internal_error:
            return ProcessingAnnotation([source], [source], message)
        return ProcessingAnnotation([source], [source], _internal_error_message(message))


# Successful ENA responses are small XML documents (a few KB). Cache hits refresh an entry's
# position; a bioproject shared across a batch stays cached while unique biosamples and runs
# cycle through.
ena_cache = RequestCache(max_size=16, retries=1)


class EnaAccessionType(StrEnum):
    BIOPROJECT = "bioproject"
    BIOSAMPLE = "biosample"
    RAW_READS = "raw_reads"


# (see https://ena-docs.readthedocs.io/en/latest/submit/general-guide/accessions.html)
ACCESSION_PATTERNS: dict[EnaAccessionType, re.Pattern[str]] = {
    EnaAccessionType.BIOPROJECT: re.compile(r"PRJ[EDN][A-Z][0-9]+"),
    EnaAccessionType.BIOSAMPLE: re.compile(r"SAM[EDN][A-Z]?[0-9]+"),
    EnaAccessionType.RAW_READS: re.compile(r"[EDS]RR[0-9]{6,}"),
}
# INSDC sometimes gives us SRA sample accessions instead of runs
INSDC_INGEST_RAW_READS_PATTERN = re.compile(r"[EDS]R[RS][0-9]{6,}")

# Accession prefixes of entities registered at NCBI (as opposed to ENA or DDBJ). Direct
# submissions may only link these if they are on the NCBI accession allow list for the entry.
NCBI_ACCESSION_PREFIXES: dict[EnaAccessionType, str] = {
    EnaAccessionType.BIOSAMPLE: "SAMN",
    EnaAccessionType.RAW_READS: "SRR",
}


def check_for_ncbi_accessions(
    accessions: list[str],
    accession_type: EnaAccessionType,
    allowed_ncbi_accessions: frozenset[str] = frozenset(),
) -> RawProcessingResult | None:
    """Return an error if any of `accessions` comes from NCBI and is not in
    `allowed_ncbi_accessions`, otherwise None."""
    prefix = NCBI_ACCESSION_PREFIXES.get(accession_type)
    if prefix is None:
        return None
    ncbi_accessions = [
        a for a in accessions if a.startswith(prefix) and a not in allowed_ncbi_accessions
    ]
    if not ncbi_accessions:
        return None
    ncbi_accessions_str = ", ".join(f"'{a}'" for a in ncbi_accessions)
    return processing_error(
        f"{ncbi_accessions_str}: linking NCBI {accession_type.replace('_', ' ')} accessions is "
        "not supported. If your raw reads are already at NCBI, please submit your assemblies "
        "to NCBI directly. To avoid this in the future, please submit your raw reads files "
        "directly along with the assemblies."
    )


def validate_accession_format(
    accession: str, accession_type: EnaAccessionType, is_insdc_ingest_group: bool
) -> tuple[list[str], RawProcessingResult | None]:
    """Return the normalised accession(s) and None, or an empty list and a RawProcessingResult
    with an error if any accession has an invalid format. Comma-separated lists are only allowed
    for RAW_READS, and SRA sample accessions only for INSDC ingested RAW_READS."""
    if accession_type == EnaAccessionType.RAW_READS:
        accessions = list(
            dict.fromkeys(a.strip().upper() for a in accession.split(",") if a.strip())
        )
    else:
        accessions = [accession.strip().upper()]
    if accession_type == EnaAccessionType.RAW_READS and is_insdc_ingest_group:
        pattern = INSDC_INGEST_RAW_READS_PATTERN
    else:
        pattern = ACCESSION_PATTERNS[accession_type]
    invalid = [a for a in accessions if not pattern.fullmatch(a)]
    if invalid:
        invalid_str = ", ".join(f"'{a}'" for a in invalid)
        return [], processing_error(
            f"{invalid_str} is/are malformatted, {accession_type.replace('_', ' ')} "
            f"accessions are expected to match the pattern '{pattern.pattern}'."
        )
    return accessions, None


class ENAVisibilityChecker:
    """Used to check ENA visibility

    Adapted from the ENAVisibilityChecker in
    ena-submission/src/ena_deposition/check_external_visibility.py.
    If anything changes in that class, check whether the update needs to
    be applied here as well.
    """

    def __init__(
        self,
        timeout_seconds: int = 10,
    ):
        self.timeout_seconds = timeout_seconds

    def check_visibility(
        self, accession: str, accession_type: EnaAccessionType
    ) -> RawProcessingResult:
        """Check ENA visibility of a single accession whose format has already been validated."""
        try:
            response = ena_cache.get_or_fetch(
                f"https://www.ebi.ac.uk/ena/browser/api/xml/{accession}",
                timeout=self.timeout_seconds,
            )
        except requests.RequestException as e:
            logger.warning(f"Failed to check ENA visibility of '{accession}': {e}")
            response = None
        if response is None or response.status_code >= HTTPStatus.INTERNAL_SERVER_ERROR:
            return RawProcessingResult(
                datum=accession,
                warnings=[
                    f"Unable to check visibility of '{accession}': could not reach ENA. Please "
                    f"verify yourself that '{accession}' is public before proceeding or we will "
                    "not be able to propagate your submission to the INSDC."
                ],
            )
        if response.status_code != HTTPStatus.OK:
            return RawProcessingResult(
                datum=accession,
                warnings=[
                    f"Accession '{accession}' is not visible on ENA. Please make '{accession}' "
                    "public before proceeding or we will not be able to propagate your "
                    "submission to the INSDC."
                ],
            )
        if accession_type == EnaAccessionType.BIOPROJECT and self._is_umbrella_project(
            response.content
        ):
            return processing_error(
                f"bioproject '{accession}' is an umbrella project. "
                "Please provide the accession of a submission project instead."
            )
        return RawProcessingResult(datum=accession)

    def _is_umbrella_project(self, xml_bytes) -> bool:
        for _, elem in ET.iterparse(io.BytesIO(xml_bytes), events=("start",)):  # noqa: S314
            if elem.tag == "UMBRELLA_PROJECT":
                return True
            if elem.tag == "SUBMISSION_PROJECT":
                return False
        return False


@dataclass(frozen=True)
class ExternalServices:
    """External services available to processing functions.

    Kept separate from `ProcessingContext` since these don't vary per accession, unlike
    `ProcessingContext`'s fields.
    """

    taxonomy_service: TaxonomyService
    ena_visibility_checker: ENAVisibilityChecker

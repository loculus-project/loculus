# ruff: noqa: S101
from dataclasses import dataclass, field, replace
from unittest import mock

import pytest
import requests
from factory_methods import (
    DEFAULT_EXTERNAL_SERVICES,
    DEFAULT_TEST_CONTEXT,
    Case,
    ProcessedEntryFactory,
    ProcessingAnnotationHelper,
    ProcessingTestCase,
    UnprocessedEntryFactory,
    build_processing_annotations,
    ts_from_ymd,
    verify_processed_entry,
)

from loculus_preprocessing import external_services
from loculus_preprocessing.config import Config, ProcessingSpec, get_config, get_processing_order
from loculus_preprocessing.datatypes import (
    AnnotationSource,
    AnnotationSourceType,
    FileCategory,
    FileIdAndNameAndReadUrl,
    FunctionArgs,
    InputMetadata,
    ProcessedEntry,
)
from loculus_preprocessing.prepro import process_all
from loculus_preprocessing.processing_functions import (
    ProcessingFunctions,
    format_authors,
    valid_authors,
)

# Config file used for testing
NO_ALIGNMENT_CONFIG = "tests/no_alignment_config.yaml"
METADATA_DEPENDENCY_CONFIG = "tests/metadata_dependency.yaml"


test_case_definitions = [
    Case(
        name="missing_required_fields",
        accession_id="0",
        expected_metadata={"concatenated_string": "LOC_0.1"},
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["name_required"],
                    ["name_required"],
                    "This field is required.",
                ),
                ProcessingAnnotationHelper(
                    ["ncbi_required_collection_date"],
                    ["required_collection_date"],
                    "This field is required. Please provide input metadata field(s): `ncbi_required_collection_date`",
                ),
            ]
        ),
    ),
    Case(
        name="missing_one_required_field",
        input_metadata={"name_required": "name"},
        accession_id="1",
        expected_metadata={
            "name_required": "name",
            "concatenated_string": "LOC_1.1",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["ncbi_required_collection_date"],
                    ["required_collection_date"],
                    "This field is required. Please provide input metadata field(s): `ncbi_required_collection_date`",
                ),
            ]
        ),
    ),
    Case(
        name="insdc_ingest group can submit without required fields",
        input_metadata={"name_required": "name"},
        accession_id="21",
        expected_metadata={
            "name_required": "name",
            "concatenated_string": "LOC_21.1",
            "required_collection_date": None,
        },
        group_id=1,
    ),
    Case(
        name="insdc_ingest group can submit authors with non-alphabetic ASCII characters",
        input_metadata={
            "name_required": "name",
            "authors": "O`Brien9, Anna; Müller (Jr) & Co, Anna_Maria?",
        },
        accession_id="23",
        expected_metadata={
            "name_required": "name",
            "concatenated_string": "LOC_23.1",
            "required_collection_date": None,
            "authors": "O`Brien9, Anna; Müller (Jr) & Co, Anna_Maria?",
        },
        group_id=1,
    ),
    Case(
        name="insdc_ingest group can submit names starting or ending with a hyphen",
        input_metadata={
            "name_required": "name",
            "authors": "Smith-, Anna; Perez, -Tom",
        },
        accession_id="24",
        expected_metadata={
            "name_required": "name",
            "concatenated_string": "LOC_24.1",
            "required_collection_date": None,
            "authors": "Smith-, Anna; Perez, -Tom",
        },
        group_id=1,
    ),
    Case(
        name="invalid_option",
        input_metadata={
            "continent": "Afrika",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="2",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Afrika/LOC_2.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["continent"],
                    ["continent"],
                    "'Afrika' is not in the list of accepted options.",
                ),
            ]
        ),
    ),
    Case(
        name="invalid_value_for_required_field_only_reports_invalid_value",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "not a date",
        },
        accession_id="22",
        expected_metadata={
            "name_required": "name",
            "concatenated_string": "LOC_22.1",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["ncbi_required_collection_date"],
                    ["required_collection_date"],
                    (
                        "'not a date' is not a valid date. "
                        "Please use the format YYYY-MM-DD, YYYY-MM or YYYY."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="collection_date_in_future",
        input_metadata={
            "collection_date": "2088-12-01",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="3",
        expected_metadata={
            "collection_date": "2088-12-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_3.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["collection_date"],
                    ["collection_date"],
                    "'2088-12-01' is in the future.",
                ),
            ]
        ),
    ),
    Case(
        name="invalid_collection_date",
        input_metadata={
            "collection_date": "01-02-2024",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="4",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_4.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["collection_date"],
                    ["collection_date"],
                    (
                        "'01-02-2024' is not a valid date. "
                        "Please use the format YYYY-MM-DD, YYYY-MM or YYYY."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="invalid_timestamp",
        input_metadata={
            "sequenced_timestamp": " 2022-11-01Europe",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="5",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_5.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["sequenced_timestamp"],
                    ["sequenced_timestamp"],
                    (
                        "Timestamp is 2022-11-01Europe which is not in parseable YYYY-MM-DD. "
                        "Parsing error: Unknown string format: 2022-11-01Europe"
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="date_only_year",
        input_metadata={
            "collection_date": "2023",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="6",
        expected_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_6.1/2022-11-01",
        },
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["collection_date"],
                    ["collection_date"],
                    "'2023' - Month and day are missing. Assuming January 1st.",
                ),
            ]
        ),
    ),
    Case(
        name="regex_match",
        input_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "regex_field": "EPI_ISL_123456",
        },
        accession_id="6",
        expected_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_6.1/2022-11-01",
            "regex_field": "EPI_ISL_123456",
            "extracted_regex_field": "123456",
        },
        expected_errors=[],
        expected_warnings=[],
    ),
    Case(
        name="regex_empty_capture_group",
        input_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "regex_field": "EPI_ISL_",
        },
        accession_id="6",
        expected_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_6.1/2022-11-01",
            "regex_field": None,
            "extracted_regex_field": None,
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["regex_field"],
                    ["regex_field"],
                    (
                        "The value 'EPI_ISL_' does not match the expected regex pattern: "
                        "'^EPI_ISL_[0-9]+$'."
                    ),
                )
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="regex_match",
        input_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "regex_field": "EPIISL_123456",
        },
        accession_id="6",
        expected_metadata={
            "collection_date": "2023-01-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_6.1/2022-11-01",
            "regex_field": None,
            "extracted_regex_field": None,
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["regex_field"],
                    ["regex_field"],
                    (
                        "The value 'EPIISL_123456' does not match the expected regex pattern: "
                        "'^EPI_ISL_[0-9]+$'."
                    ),
                ),
                ProcessingAnnotationHelper(
                    ["regex_field"],
                    ["extracted_regex_field"],
                    (
                        "The value 'EPIISL_123456' does not match the expected regex pattern: "
                        "'^EPI_ISL_(?P<id>[0-9]+)?$'."
                    ),
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="date_no_day",
        input_metadata={
            "collection_date": "2023-12",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="7",
        expected_metadata={
            "collection_date": "2023-12-01",
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_7.1/2022-11-01",
        },
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["collection_date"],
                    ["collection_date"],
                    "'2023-12' - Day is missing. Assuming the 1st.",
                ),
            ]
        ),
    ),
    Case(
        name="invalid_int",
        input_metadata={
            "age_int": "asdf",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="8",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_8.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["age_int"], ["age_int"], "Invalid int value: asdf for field age_int."
                ),
            ]
        ),
    ),
    Case(
        name="invalid_float",
        input_metadata={
            "percentage_float": "asdf",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="9",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_9.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["percentage_float"],
                    ["percentage_float"],
                    "Invalid float value: asdf for field percentage_float.",
                ),
            ]
        ),
    ),
    Case(
        name="invalid_date",
        input_metadata={
            "name_required": "name",
            "other_date": "01-02-2024",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="10",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_10.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["other_date"],
                    ["other_date"],
                    (
                        "Date is 01-02-2024 which is not in the required format YYYY-MM-DD. "
                        "Parsing error: time data '01-02-2024' does not match format '%Y-%m-%d'"
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="invalid_boolean",
        input_metadata={
            "name_required": "name",
            "is_lab_host_bool": "maybe",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="11",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_11.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["is_lab_host_bool"],
                    ["is_lab_host_bool"],
                    "Invalid boolean value: maybe for field is_lab_host_bool.",
                ),
            ]
        ),
    ),
    Case(
        name="warn_potential_author_error",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Anna Smith, Cameron Tucker",
        },
        accession_id="12",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_12.1/2022-11-01",
            "authors": "Anna Smith, Cameron Tucker",
        },
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    (
                        "The authors list might not be using the Loculus "
                        "format. Please ensure that authors are separated by semi-colons. Each "
                        "author's name should be in the format 'last name, first name;'. Last name(s) "
                        "is mandatory, a comma is mandatory to separate first names/initials from last "
                        "name. Only ASCII alphabetical characters A-Z are allowed. For example: "
                        "'Smith, Anna; Perez, Tom J.; Xu, X.L.;' or 'Xu,;' if the first name is "
                        "unknown."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="warn_spaced_hyphen_in_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Smith- Jones, Anna; Perez, Tom -Juan; Xu - Li, X.; Lee, Tom - J",
        },
        accession_id="12",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_12.1/2022-11-01",
            "authors": "Smith-Jones, Anna; Perez, Tom-Juan; Xu-Li, X.; Lee, Tom-J.",
        },
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    (
                        "Authors list contains spaces around hyphens: "
                        "'Smith- Jones', 'Tom -Juan', 'Xu - Li', 'Tom - J'. Hyphenated names "
                        "should not "
                        "contain spaces around the hyphen, e.g. `Smith-Jones, Anna-Maria`. "
                        "Spaces around these hyphens have been removed automatically."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="error_name_starting_or_ending_with_hyphen_in_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Smith-, Anna; Perez, - Tom; Xu, X.",
        },
        accession_id="12",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_12.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    "Invalid name(s): 'Smith-', '-Tom'. Names must not start or end with a hyphen.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="non_latin_characters_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Pérez, José; Bailley, François; 汉",
        },
        accession_id="13",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_13.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    "Unsupported non-Latin character encountered: 汉 (U+6C49).",
                ),
            ]
        ),
    ),
    Case(
        name="diacritics_in_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Pérez, José; Bailley, François; Møller, Anäis; Wałęsa, Lech",
        },
        accession_id="13",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_13.1/2022-11-01",
            "authors": "Pérez, José; Bailley, François; Møller, Anäis; Wałęsa, Lech",
        },
        expected_errors=[],
        expected_warnings=[],
    ),
    Case(
        name="nan_float",
        input_metadata={
            "percentage_float": "NaN",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="14",
        expected_metadata={
            "percentage_float": None,
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_14.1/2022-11-01",
        },
        expected_errors=[],
    ),
    Case(
        name="infinity_float",
        input_metadata={
            "percentage_float": "Infinity",
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
        },
        accession_id="15",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_15.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["percentage_float"],
                    ["percentage_float"],
                    "Invalid float value: Infinity for field percentage_float.",
                ),
            ]
        ),
    ),
    Case(
        name="and_in_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Smith, Anna; Perez, Tom J. and Xu X.L.",
        },
        accession_id="16",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_16.1/2022-11-01",
            "authors": "Smith, Anna; Perez, Tom J. and Xu X. L.",
        },
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    (
                        "Authors list contains 'and'. "
                        "This may indicate a misformatted authors list. Authors should always be "
                        "separated by semi-colons only e.g. `Smith, Anna; Perez, Tom J.; Xu, X.L.`."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="trailing_dots_in_authors",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": (
                "Smith, John II; Doe, A.B.C.; Lee, J D; Smith, Anna; Perez, Tom J.; Xu, X.L.; "
                "SMITH, AMY; Smith, AD; Black, W. C. IV; Dantas, Pedro HLF; Diclaro, J.W.II; "
                "Ramirez, II II; Xu, X.L"
            ),
        },
        accession_id="16",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_16.1/2022-11-01",
            "authors": (
                "Smith, John II; Doe, A. B. C.; Lee, J. D.; Smith, Anna; Perez, Tom J.; "
                "Xu, X. L.; SMITH, AMY; Smith, A. D.; Black, W. C. IV; Dantas, Pedro H. L. F.; "
                "Diclaro, J. W. II; Ramirez, I. I. II; Xu, X. L."
            ),
        },
        expected_errors=[],
        expected_warnings=[],
    ),
    Case(
        name="invalid_author_names_listed",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Smith, Anna; Invalid Name; BadFormat123; Perez, Tom J.; 12345; NoComma",
        },
        accession_id="17",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_17.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["authors"],
                    ["authors"],
                    (
                        "Invalid name(s): 'Invalid Name'; 'BadFormat123'; '12345' ... and 1 others. "
                        "Please ensure that authors are separated by semi-colons. Each author's name "
                        "should be in the format 'last name, first name;'. Last name(s) is mandatory, "
                        "a comma is mandatory to separate first names/initials from last name. "
                        "Only ASCII alphabetical characters A-Z are allowed. For example: "
                        "'Smith, Anna; Perez, Tom J.; Xu, X.L.;' or 'Xu,;' if the first name is "
                        "unknown."
                    ),
                ),
            ]
        ),
    ),
    Case(
        name="strip_spaces_in_metadata",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": " Smith, John II; Doe, A.B.C. \t",
            "regex_field": "\n EPI_ISL_123456 \n",
        },
        accession_id="16",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_16.1/2022-11-01",
            "authors": "Smith, John II; Doe, A. B. C.",
            "regex_field": "EPI_ISL_123456",
            "extracted_regex_field": "123456",
        },
        expected_errors=[],
        expected_warnings=[],
    ),
]

accepted_authors = {
    "Xi, L.; Yu, X.;": "Xi, L.; Yu, X.",
    "Xi,L;Yu,X.;": "Xi, L.; Yu, X.",
    "Xi,;Yu,X.;": "Xi, ; Yu, X.",
    "Xi, ;Yu,X.;": "Xi, ; Yu, X.",
    "Xi, ;Yu,X.": "Xi, ; Yu, X.",
    "Xi,;": "Xi,",
    "Xi,": "Xi,",
    "O'Brian, Anna Maria; Perez, Jose X.;": "O'Brian, Anna Maria; Perez, Jose X.",
    "Smith,Anna Maria;Perez,Jose X;": "Smith, Anna Maria; Perez, Jose X.",
    "de souza, a.": "de souza, A.",
    "McGregor, Ewan": "McGregor, Ewan",
    "'t Hooft, Gerard": "'t Hooft, Gerard",
    "Tandoc, A. 3rd": "Tandoc, A. 3rd",
    "Perez, J-P": "Perez, J.-P.",
    "Perez, J.-P.": "Perez, J.-P.",
    "Perez, Anna-Maria": "Perez, Anna-Maria",
    "Perez, Tom-J": "Perez, Tom-J.",
}
# Only accepted for the INSDC ingest group
accepted_authors_all_ascii = [
    "Nebenf##hr, M.",
    "Lee Cynthia K, [. U. S. ].'; 'Monath Thomas P, [. U. S. ].';",
    "An?elic Dmitrovic,B.",
    "Dall&aposAmico, L.",
    "Smith9, Anna;",
    "O`Brien, Anna;",
]
never_accepted_authors = [
    ";",
    ",;",
    " ,;",
    ",X.;Yu,X.",
    ",;Yu,X.",
    "Anna Maria Smith; Jose X. Perez",
    "Anna Maria Smith;",
    "Anna Maria Smith",
    "Smith, Anna, Maria",
    "Anna Smith, Cameron Tucker, and Jose Perez",
    "Count4th, EwanMcGregor, Count4th",
]

RAW_READS_FILES = {
    FileCategory.RAW_READS: [
        FileIdAndNameAndReadUrl(
            fileId="file-raw-reads", name="reads.fastq.gz", url="http://example.com/reads.fastq.gz"
        )
    ]
}

test_metadata_dependency_test_definitions = [
    Case(
        name="metadata_dependencies_all_present",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "2022",
            "multi_dep": "present",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
            "required_when_raw_reads": "present",
        },
        input_files=RAW_READS_FILES,
        accession_id="18",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_18.1/2022-11-01",
            "continent": "Asia",
            "A": "2022-01-01",
            "depends_on_A": "Asia/LOC_18.1/2022-01-01",
            "multi_dep": "present",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
            "required_when_raw_reads": "present",
        },
        expected_files=RAW_READS_FILES,
        expected_errors=[],
        expected_warnings=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["A"],
                    ["A"],
                    "'2022' - Month and day are missing. Assuming January 1st.",
                ),
            ]
        ),
    ),
    Case(
        name="raw_reads_prerequisite_missing",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_raw_reads": "",
            "multi_dep": "present",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
        },
        input_files=RAW_READS_FILES,
        accession_id="30",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_30.1/2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "depends_on_A": "Asia/LOC_30.1/2022-11-01",
            "multi_dep": "present",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
        },
        expected_files=RAW_READS_FILES,
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["required_when_raw_reads"],
                    ["required_when_raw_reads"],
                    "This field is required when raw reads are provided.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="processed_field_prerequisite_missing",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_processed_A": "",
            "multi_dep": "present",
            "required_when_input_A": "present",
        },
        accession_id="32",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_32.1/2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "depends_on_A": "Asia/LOC_32.1/2022-11-01",
            "multi_dep": "present",
            "required_when_input_A": "present",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["required_when_processed_A"],
                    ["required_when_processed_A"],
                    "This field is required when `A` exists.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="required_when_input_A",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "not_a_date",
        },
        accession_id="32",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_32.1/2022-11-01",
            "continent": "Asia",
            "depends_on_A": "Asia/LOC_32.1",
            "A": None,
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["A"],
                    ["A"],
                    (
                        "'not_a_date' is not a valid date. "
                        "Please use the format YYYY-MM-DD, YYYY-MM or YYYY."
                    ),
                ),
                ProcessingAnnotationHelper(
                    ["required_when_input_A"],
                    ["required_when_input_A"],
                    "This field is required when `A` is provided.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="missing_multi_dep_fails_when_one_requiredWhen_condition_present",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
        },
        accession_id="32",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_32.1/2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
            "depends_on_A": "Asia/LOC_32.1/2022-11-01",
        },
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["multi_dep"],
                    ["multi_dep"],
                    "This field is required when `A` exists.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
    Case(
        name="missing_multi_dep_fails_when_all_requiredWhen_condition_present",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_input_A": "present",
            "required_when_processed_A": "present",
            "required_when_raw_reads": "present",
        },
        input_files=RAW_READS_FILES,
        accession_id="32",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "Asia/LOC_32.1/2022-11-01",
            "continent": "Asia",
            "A": "2022-11-01",
            "required_when_input_A": "present",
            "depends_on_A": "Asia/LOC_32.1/2022-11-01",
            "required_when_processed_A": "present",
            "required_when_raw_reads": "present",
        },
        expected_files=RAW_READS_FILES,
        expected_errors=build_processing_annotations(
            [
                ProcessingAnnotationHelper(
                    ["multi_dep"],
                    ["multi_dep"],
                    "This field is required when `A` exists.",
                ),
                ProcessingAnnotationHelper(
                    ["multi_dep"],
                    ["multi_dep"],
                    "This field is required when raw reads are provided.",
                ),
            ]
        ),
        expected_warnings=[],
    ),
]


@pytest.fixture(scope="module")
def config():
    return get_config(NO_ALIGNMENT_CONFIG, ignore_args=True)


def generate_config_with_deps() -> Config:
    config = get_config(NO_ALIGNMENT_CONFIG, ignore_args=True)
    dependency_fields = get_config(METADATA_DEPENDENCY_CONFIG, ignore_args=True).processing_spec
    config.processing_spec.update(dependency_fields)
    config.processing_order = get_processing_order(config)
    return config


@pytest.fixture(scope="module")
def factory_custom(config):
    return ProcessedEntryFactory(all_metadata_fields=list(config.processing_spec.keys()))


def process_single_entry(
    test_case: ProcessingTestCase, config: Config, dataset_dir: str = "temp"
) -> ProcessedEntry:
    result = process_all([test_case.input], dataset_dir, config)
    return result[0].processed_entry


@pytest.mark.parametrize("test_case_def", test_case_definitions, ids=lambda tc: tc.name)
def test_preprocessing(test_case_def: Case, config: Config, factory_custom: ProcessedEntryFactory):
    test_case = test_case_def.create_test_case(factory_custom)
    processed_entry = process_single_entry(test_case, config)
    verify_processed_entry(processed_entry, test_case.expected_output, test_case.name)


file_case_definitions = [
    Case(
        name="with file",
        input_metadata={
            "name_required": "name",
            "ncbi_required_collection_date": "2022-11-01",
            "authors": "Smith, Anna; Perez, Tom J.",
        },
        input_files={
            FileCategory.RAW_READS: [
                FileIdAndNameAndReadUrl(
                    fileId="file-id-0001",
                    name="reads_R1.fastq",
                    url="https://example.com/reads_R1.fastq",
                ),
                FileIdAndNameAndReadUrl(
                    fileId="file-id-0002",
                    name="reads_R2.fastq",
                    url="https://example.com/reads_R2.fastq",
                ),
            ]
        },
        accession_id="1",
        expected_metadata={
            "name_required": "name",
            "required_collection_date": "2022-11-01",
            "concatenated_string": "LOC_1.1/2022-11-01",
            "authors": "Smith, Anna; Perez, Tom J.",
        },
        expected_files={
            FileCategory.RAW_READS: [
                FileIdAndNameAndReadUrl(
                    fileId="file-id-0001",
                    name="reads_R1.fastq",
                    url="https://example.com/reads_R1.fastq",
                ),
                FileIdAndNameAndReadUrl(
                    fileId="file-id-0002",
                    name="reads_R2.fastq",
                    url="https://example.com/reads_R2.fastq",
                ),
            ]
        },
        expected_errors=[],
        expected_warnings=[],
    ),
]


@pytest.mark.parametrize("test_case_def", file_case_definitions, ids=lambda tc: tc.name)
def test_files_passed_through(
    test_case_def: Case, config: Config, factory_custom: ProcessedEntryFactory
):
    test_case = test_case_def.create_test_case(factory_custom)
    with mock.patch(
        "loculus_preprocessing.external_services.FileProcessingService.process_files",
        return_value=[],
    ):
        processed_entry = process_single_entry(test_case, config)
    verify_processed_entry(processed_entry, test_case.expected_output, test_case.name)


@pytest.mark.parametrize(
    "test_case_def",
    test_metadata_dependency_test_definitions,
    ids=lambda tc: f"metadata fields with dependencies use processed fields {tc.name}",
)
def test_preprocessing_metadata_dependencies(test_case_def: Case):
    config = generate_config_with_deps()
    factory_custom = ProcessedEntryFactory(all_metadata_fields=list(config.processing_spec.keys()))
    test_case = test_case_def.create_test_case(factory_custom)
    with mock.patch(
        "loculus_preprocessing.external_services.FileProcessingService.process_files",
        return_value=[],
    ):
        processed_entry = process_single_entry(test_case, config)
    verify_processed_entry(processed_entry, test_case.expected_output, test_case.name)


@pytest.mark.parametrize(
    ("condition", "match"),
    [
        ("files.not_a_category", "non-existing file category"),
        ("processed.field", "lists itself"),
    ],
)
def test_required_when_validation(condition: str, match: str) -> None:
    with pytest.raises(ValueError, match=match):
        Config(
            processing_spec={
                "field": ProcessingSpec(inputs={"input": "field"}, required_when=[condition]),
                "no_input_field": ProcessingSpec(inputs={}, no_input=True),
            }
        )


def test_required_when_conflicts_with_required() -> None:
    with pytest.raises(ValueError, match="both 'required: true' and 'requiredWhen'"):
        Config(
            processing_spec={
                "field": ProcessingSpec(
                    inputs={"input": "field"}, required=True, required_when=["files.rawReads"]
                )
            }
        )


def test_processing_order() -> None:
    """`depends_on_A` reads the processed value of `A`, so `A` must be processed first."""
    config = generate_config_with_deps()
    test_case = Case(
        name="processing_order",
        input_metadata={"continent": "Asia", "A": "2022-11-01"},
        accession_id="40",
    ).create_test_case(ProcessedEntryFactory())

    # Correct order includes the processed value of A; the wrong order builds depends_on_A first.
    correct_order = process_single_entry(test_case, config)
    assert correct_order.data.metadata["depends_on_A"] == "Asia/LOC_40.1/2022-11-01"

    config.processing_order = tuple(
        ["depends_on_A"] + [f for f in config.processing_order if f != "depends_on_A"]
    )
    wrong_order = process_single_entry(test_case, config)
    assert wrong_order.data.metadata["depends_on_A"] == "Asia/LOC_40.1"


def test_required_field_message_lists_only_user_input_fields() -> None:
    config = get_config(NO_ALIGNMENT_CONFIG, ignore_args=True)
    config.extra_input_fields.append("extra_user_input")
    config.processing_spec.update(
        {
            "user_input": ProcessingSpec(function="identity", inputs={"input": "user_input"}),
            "non_user_input": ProcessingSpec(
                function="identity", inputs={"input": "non_user_input"}, no_input=True
            ),
            "required_field": ProcessingSpec(
                function="identity",
                inputs={
                    "input": "user_input",
                    # extraInputField without a processing spec, must be part of message
                    "extra": "extra_user_input",
                    "fallback": "non_user_input",
                    # Internal source with no spec, must not be part of message
                    "internal": "ASSIGNED_REFERENCE",
                },
                required=True,
            ),
        }
    )
    config.processing_order = get_processing_order(config)

    entry = UnprocessedEntryFactory.create_unprocessed_entry(
        metadata_dict={"name_required": "name"},
        accession_id="0",
        sequences={"main": None},
    )
    processed_entry = process_all([entry], "temp_dataset_dir", config)[0].processed_entry

    messages = {
        annotation.processedFields[0].name: annotation.message
        for annotation in processed_entry.errors
        if annotation.processedFields
    }
    assert messages["required_field"] == (
        "This field is required. "
        "Please provide input metadata field(s): `user_input`, `extra_user_input`"
    )


@pytest.mark.parametrize(
    ("field_name", "value", "is_insdc_ingest", "expected_errors", "expected_warnings"),
    [
        # A field marked `noInput` may not be provided by the user
        (
            "non_user_input",
            "illegal_user_input",
            False,
            [],
            ["Metadata field `non_user_input` may not be provided as input and will be ignored."],
        ),
        # A field without a processing spec and not declared as an extraInputField
        (
            "unrecognized_field",
            "some_value",
            False,
            [],
            ["Metadata field `unrecognized_field` is not recognized and will be ignored."],
        ),
        # extraInputFields are recognized even though they have no processing spec
        ("extra_input_field", "some_value", False, [], []),
        # Nothing is checked if no value was provided, e.g. an empty column
        ("non_user_input", "", False, [], []),
        ("unrecognized_field", "", False, [], []),
        # The INSDC ingest group submits fields that users may not, and is not checked
        ("non_user_input", "illegal_user_input", True, [], []),
        ("unrecognized_field", "some_value", True, [], []),
    ],
)
def test_submitted_metadata_is_checked_against_config(
    field_name: str,
    value: str,
    is_insdc_ingest: bool,
    expected_errors: list[str],
    expected_warnings: list[str],
) -> None:
    config = get_config(NO_ALIGNMENT_CONFIG, ignore_args=True)
    config.extra_input_fields.append("extra_input_field")
    config.processing_spec["non_user_input"] = ProcessingSpec(
        function="identity",
        inputs={"input": "non_user_input"},
        no_input=True,
    )
    config.processing_order = get_processing_order(config)

    entry = UnprocessedEntryFactory.create_unprocessed_entry(
        metadata_dict={field_name: value},
        accession_id="0",
        sequences={"main": None},
        group_id=config.insdc_ingest_group_id if is_insdc_ingest else 2,
    )
    processed_entry = process_all([entry], "temp_dataset_dir", config)[0].processed_entry

    # Other errors (e.g. missing required fields) are unrelated to the submitted field
    errors = [
        annotation.message
        for annotation in processed_entry.errors
        if annotation.processedFields and annotation.processedFields[0].name == field_name
    ]
    assert errors == expected_errors
    assert [annotation.message for annotation in processed_entry.warnings] == expected_warnings


def test_preprocessing_without_consensus_sequences(config: Config) -> None:
    sequence_name = "entry without sequences"
    sequence_entry_data = UnprocessedEntryFactory.create_unprocessed_entry(
        metadata_dict={
            "ncbi_required_collection_date": "2024-01-01",
            "name_required": sequence_name,
        },
        accession_id="01",
        sequences={},
    )

    result = process_all([sequence_entry_data], "temp_dataset_dir", config)
    processed_entry = result[0].processed_entry

    assert processed_entry.errors == []
    assert processed_entry.warnings == []
    assert processed_entry.data.metadata["name_required"] == sequence_name
    assert processed_entry.data.unalignedNucleotideSequences == {}
    assert processed_entry.data.alignedNucleotideSequences == {}
    assert processed_entry.data.nucleotideInsertions == {}
    assert processed_entry.data.alignedAminoAcidSequences == {}
    assert processed_entry.data.aminoAcidInsertions == {}


@pytest.mark.parametrize(
    ("authors", "allow_all_ascii", "expected"),
    [
        (accepted_authors, False, True),
        (accepted_authors, True, True),
        (accepted_authors_all_ascii, False, False),
        (accepted_authors_all_ascii, True, True),
        (never_accepted_authors, False, False),
        (never_accepted_authors, True, False),
    ],
)
def test_valid_authors(
    authors: list[str],
    allow_all_ascii: bool,
    expected: bool,
) -> None:
    for author in authors:
        assert valid_authors(author, allow_all_ascii=allow_all_ascii) is expected, (
            f"{author!r}: expected {expected} with allow_all_ascii={allow_all_ascii}"
        )


def test_format_authors() -> None:
    for author, formatted_author in accepted_authors.items():
        if format_authors(author) != formatted_author:
            print(format_authors(author))
            msg = (
                f"{author} is not formatted: '{format_authors(author)}' "
                f"as expected: '{formatted_author}'"
            )
            raise AssertionError(msg)


@dataclass
class DateRangeCase:
    name: str
    date: str
    field_type: str
    submitted_at: str
    release_date: str | None = None
    expected_datum: str | None = None
    expected_error: str | None = None


date_range_cases = [
    DateRangeCase(
        name="dateRangeString: 2021-12 should be returned as is.",
        date="2021-12",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 12, 15),
        expected_datum="2021-12",
    ),
    DateRangeCase(
        name="dateRangeLower: 2021-12 should be returned as 2021-12-01.",
        date="2021-12",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2021, 12, 15),
        expected_datum="2021-12-01",
    ),
    DateRangeCase(
        name="dateRangeUpper: 2021-12 should be returned as 2021-12-31.",
        date="2021-12",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 12, 15),
        expected_datum="2021-12-31",
    ),
    DateRangeCase(
        name="dateRangeUpper: 2021-12 should be returned as submittedAt time: 2021-12-15.",
        date="2021-12",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 12, 15),
        expected_datum="2021-12-15",
    ),
    DateRangeCase(
        name="dateRangeUpper: 2021-02 should be returned as 2021-02-28.",
        date="2021-02",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 3, 15),
        expected_datum="2021-02-28",
    ),
    DateRangeCase(
        name="dateRangeUpper: 2021 should be returned as 2021-12-15.",
        date="2021",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 12, 15),
        expected_datum="2021-12-15",
    ),
    DateRangeCase(
        name="dateRangeUpper: 2021 should be returned as 2021-12-31.",
        date="2021",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 15),
        expected_datum="2021-12-31",
    ),
    DateRangeCase(
        name=(
            "dateRangeUpper: 2021-12 with releaseDate 2021-12-15 should be returned as 2021-12-15."
        ),
        date="2021-12",
        release_date="2021-12-15",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 12, 16),
        expected_datum="2021-12-15",
    ),
    DateRangeCase(
        name=(
            "dateRangeUpper: empty date with releaseDate 2021-12-15 should be returned as "
            "2021-12-15."
        ),
        date="",
        release_date="2021-12-15",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 12, 16),
        expected_datum="2021-12-15",
    ),
    DateRangeCase(
        name="dateRangeString: empty date should be returned as None.",
        date="",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2021, 12, 16),
    ),
    DateRangeCase(
        name="dateRangeString: invalid date is reported as an error.",
        date="not.date",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2021, 12, 16),
        expected_error=(
            "'not.date' is not a valid date. Please use the format YYYY-MM-DD, YYYY-MM or YYYY."
        ),
    ),
    DateRangeCase(
        name="dateRangeLower: invalid date is only reported by dateRangeString.",
        date="not.date",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2021, 12, 16),
    ),
    DateRangeCase(
        name="dateRangeUpper: invalid date is only reported by dateRangeString.",
        date="not.date",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 12, 16),
    ),
    DateRangeCase(
        name="dateRangeLower: empty date should be returned as None.",
        date="",
        release_date="2021-12-15",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2021, 12, 16),
    ),
    DateRangeCase(
        name="dateRangeLower: lucene range should return lower bound.",
        date="[2021-01-02 TO 2021-06-30]",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-01-02",
    ),
    DateRangeCase(
        name="dateRangeLower: lucene range should return lower bound of leading year.",
        date="[2021 TO 2021-06-30]",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-01-01",
    ),
    DateRangeCase(
        name="dateRangeUpper: lucene range should return upper bound.",
        date="[2021-01-01 TO 2021-06-30]",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-06-30",
    ),
    DateRangeCase(
        name="dateRangeUpper: lucene range should return upper bound of final date.",
        date="[2021-01-01 TO 2021]",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-12-31",
    ),
    DateRangeCase(
        name="dateRangeString: lucene day range should be compressed to month range.",
        date="[2021-05-01 TO 2021-06-30]",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-05/2021-06",
    ),
    DateRangeCase(
        name="dateRangeString: lucene year range should be compressed to month range.",
        date="[2021 TO 2021-06]",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-01/2021-06",
    ),
    DateRangeCase(
        name="dateRangeLower: ISO range should return lower bound.",
        date="2021-03-05/2021-06-30",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-03-05",
    ),
    DateRangeCase(
        name="dateRangeLower: ISO range should return lower bound of leading date.",
        date="2021/2021-06-30",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-01-01",
    ),
    DateRangeCase(
        name="dateRangeUpper: ISO range should return upper bound.",
        date="2021-01-01/2021-06-12",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-06-12",
    ),
    DateRangeCase(
        name="dateRangeUpper: ISO range should return upper bound of trailing date.",
        date="2021-01-01/2021-06",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-06-30",
    ),
    DateRangeCase(
        name="dateRangeString: ISO range should be returned compressed to month range.",
        date="2020-01/2021-06-30",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2020-01/2021-06",
    ),
    DateRangeCase(
        name="Invalid date range format is reported as an error.",
        date="20-01-2020/2021-06-30",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_error=(
            "'20-01-2020/2021-06-30' is not a valid date range. "
            "Please use the format YYYY-MM-DD/YYYY-MM-DD."
        ),
    ),
    DateRangeCase(
        name="dateRangeUpper: invalid date range format is only reported by dateRangeString.",
        date="20-01-2020/2021-06-30",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2022, 1, 1),
    ),
    DateRangeCase(
        name="Date range with lower bound after upper bound is reported as an error.",
        date="2022-01-01/2021-06-30",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_error=(
            "'2022-01-01/2021-06-30' is an invalid date range. "
            "Lower bound: 2022-01-01 00:00:00+00:00 is after upper bound: "
            "2021-06-30 00:00:00+00:00."
        ),
    ),
    DateRangeCase(
        name="Years are compressed in dateRangeString.",
        date="[2021-01-01 TO 2021-12-31]",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 6, 15),
        expected_datum="2021",
    ),
    DateRangeCase(
        name="Multiple years are compressed in dateRangeString.",
        date="[2021-01-01 TO 2022-12-31]",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2024, 6, 15),
        expected_datum="2021/2022",
    ),
    DateRangeCase(
        name="Months are compressed in dateRangeString (also for leap years).",
        date="[2024-02-01 TO 2024-02-29]",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2024, 6, 15),
        expected_datum="2024-02",
    ),
    DateRangeCase(
        name="dateRangeUpper: lucene range upper bound should be tightened by submittedAt.",
        date="[2021-01-01 TO 2021-12-31]",
        field_type="dateRangeUpper",
        submitted_at=ts_from_ymd(2021, 6, 15),
        expected_datum="2021-06-15",
    ),
    DateRangeCase(
        name="dateRangeString: leading and trailing whitespace is ignored.",
        date="  2021-05-03 ",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-05-03",
    ),
    DateRangeCase(
        name="dateRangeLower: leading whitespace is ignored for partial dates.",
        date=" 2021-05",
        field_type="dateRangeLower",
        submitted_at=ts_from_ymd(2022, 1, 1),
        expected_datum="2021-05-01",
    ),
    DateRangeCase(
        name="dateRangeString: whitespace-only date is treated as empty.",
        date="   ",
        field_type="dateRangeString",
        submitted_at=ts_from_ymd(2022, 1, 1),
    ),
]


@pytest.mark.parametrize("case", date_range_cases, ids=lambda c: c.name)
def test_parse_date_into_range(case: DateRangeCase) -> None:
    input_data: InputMetadata = {"date": case.date}
    if case.release_date is not None:
        input_data["releaseDate"] = case.release_date

    result = ProcessingFunctions.parse_date_into_range(
        input_data,
        "field_name",
        ["field_name"],
        {"fieldType": case.field_type},
        replace(DEFAULT_TEST_CONTEXT, submitted_at=case.submitted_at),
        DEFAULT_EXTERNAL_SERVICES,
    )

    if case.expected_error is not None:
        assert result.errors[0] == case.expected_error, case.name
    else:
        assert result.errors == [], case.name
        assert result.datum == case.expected_datum, case.name


@pytest.mark.parametrize(
    ("function_name", "input_key", "raw_value", "expected_datum"),
    [
        ("check_date", "date", " 2021-05-03", "2021-05-03"),
        ("check_date", "date", "2021-05-03\t", "2021-05-03"),
        ("check_date", "date", "   ", None),
        ("parse_and_assert_past_date", "date", " 2021-05-03 ", "2021-05-03"),
        ("parse_and_assert_past_date", "date", " 2021-05", "2021-05-01"),
        ("parse_and_assert_past_date", "date", "   ", None),
        ("parse_timestamp", "timestamp", " 2022-11-01T00:00:00Z ", "2022-11-01"),
        ("parse_timestamp", "timestamp", "   ", None),
    ],
)
def test_date_functions_ignore_surrounding_whitespace(
    function_name: str, input_key: str, raw_value: str, expected_datum: str | None
) -> None:
    result = getattr(ProcessingFunctions, function_name)(
        {input_key: raw_value},
        "field_name",
        ["field_name"],
        {},
        DEFAULT_TEST_CONTEXT,
        DEFAULT_EXTERNAL_SERVICES,
    )

    assert result.errors == []
    assert result.datum == expected_datum


@dataclass
class ConcatenateCase:
    name: str
    input_data: InputMetadata
    input_fields: list[str]
    concatenate_args: FunctionArgs
    expected: str


concatenate_cases = [
    ConcatenateCase(
        name="date_range_converted_to_lucene",
        input_data={"date": "2021-01-01/2021-12-31", "country": "USA"},
        input_fields=["date", "country"],
        concatenate_args={
            "order": ["date", "country"],
            "type": ["dateRangeString", "string"],
        },
        expected="2021-01-01_TO_2021-12-31/USA",
    ),
    ConcatenateCase(
        name="empty_fields_at_start_dropped",
        input_data={"someInt": "", "geoLocCountry": "", "sampleCollectionDate": "2025"},
        input_fields=["geoLocCountry", "sampleCollectionDate"],
        concatenate_args={
            "order": ["someInt", "geoLocCountry", "ACCESSION_VERSION", "sampleCollectionDate"],
            "type": ["integer", "string", "ACCESSION_VERSION", "date"],
        },
        expected="accession.1/2025-01-01",
    ),
    ConcatenateCase(
        name="empty_field_in_middle_with_no_fallback_results_is_not_dropped",
        input_data={"someInt": "0", "geoLocCountry": "", "sampleCollectionDate": "2025"},
        input_fields=["geoLocCountry", "sampleCollectionDate"],
        concatenate_args={
            "order": ["someInt", "geoLocCountry", "ACCESSION_VERSION", "sampleCollectionDate"],
            "type": ["integer", "string", "ACCESSION_VERSION", "date"],
        },
        expected="0//accession.1/2025-01-01",
    ),
    ConcatenateCase(
        name="empty_field_uses_fallback_value",
        input_data={"someInt": "", "geoLocCountry": "", "sampleCollectionDate": ""},
        input_fields=["geoLocCountry", "sampleCollectionDate"],
        concatenate_args={
            "order": ["someInt", "geoLocCountry", "ACCESSION_VERSION", "sampleCollectionDate"],
            "type": ["integer", "string", "ACCESSION_VERSION", "date"],
            "fallback_value": "unknown",
        },
        expected="unknown/unknown/accession.1/unknown",
    ),
    ConcatenateCase(
        name="concatenate_only_uses_fields_in_list",
        input_data={"someInt": "0", "geoLocCountry": "", "sampleCollectionDate": "2025"},
        input_fields=["geoLocCountry", "sampleCollectionDate"],
        concatenate_args={
            "order": ["someInt", "geoLocCountry", "sampleCollectionDate"],
            "type": ["integer", "string", "date"],
            "fallback_value": "unknown",
        },
        expected="0/unknown/2025-01-01",
    ),
]


@pytest.mark.parametrize("case", concatenate_cases, ids=lambda c: c.name)
def test_concatenate(case: ConcatenateCase) -> None:
    result = ProcessingFunctions.concatenate(
        input_data=case.input_data,
        output_field="displayName",
        input_fields=case.input_fields,
        args=case.concatenate_args,
        context=DEFAULT_TEST_CONTEXT,
        external_services=DEFAULT_EXTERNAL_SERVICES,
    )
    assert result.datum == case.expected


@dataclass
class DisplayNameCase:
    name: str
    specimen_collector_id: str | None
    submission_id: str
    geo_loc_country: str
    sample_collection_date: str
    extra_args: FunctionArgs = field(default_factory=dict)
    expected_regular: str = ""
    expected_insdc: str = ""
    expected_prefix: str = ""
    warning_regular: str | None = None
    warning_insdc: str | None = None
    warning_prefix: str | None = None


unparseable_identifier_warning = (
    "specimenCollectorSampleId and submissionId could not be parsed, using "
    "ACCESSION_VERSION in displayName instead. To include your own identifier, "
    "remove whitespace and '/' characters or use the format '<any>/<any>/<identifier>/<date>' "
    "and we will parse the `identifier` from the submission."
)


display_name_cases = [
    DisplayNameCase(
        name="no_specimen_collector_id",
        specimen_collector_id="",
        submission_id="mySample",
        geo_loc_country="Switzerland",
        sample_collection_date="2025",
        expected_regular="DENV-1/Switzerland/mySample/2025",
        expected_insdc="DENV-1/Switzerland/accession.1/2025",
        expected_prefix="hYF/Switzerland/mySample/2025",
    ),
    DisplayNameCase(
        name="specimen_collector_id_plain",
        specimen_collector_id="myCollectorSample",
        submission_id="mySample",
        geo_loc_country="Switzerland",
        sample_collection_date="2025",
        expected_regular="DENV-1/Switzerland/myCollectorSample/2025",
        expected_insdc="DENV-1/Switzerland/myCollectorSample/2025",
        expected_prefix="hYF/Switzerland/myCollectorSample/2025",
    ),
    DisplayNameCase(
        name="specimen_collector_id_matches_regex_extracts_identifier",
        specimen_collector_id="hDENV1/Germany/myExtractedSample/2025",
        submission_id="mySample",
        geo_loc_country="Switzerland",
        sample_collection_date="2025",
        expected_regular="DENV-1/Switzerland/myExtractedSample/2025",
        expected_insdc="DENV-1/Switzerland/accession.1/2025",  # INSDC never uses regex
        expected_prefix="hYF/Switzerland/myExtractedSample/2025",
    ),
    DisplayNameCase(
        name="specimen_collector_id_no_regex_match_falls_back_to_submission_id",
        specimen_collector_id="hDENV1/Germany/somethingElse/myExtractedSample/2025",
        submission_id="mySample",
        geo_loc_country="Switzerland",
        sample_collection_date="2025",
        expected_regular="DENV-1/Switzerland/mySample/2025",
        expected_insdc="DENV-1/Switzerland/accession.1/2025",  # INSDC never uses regex
        expected_prefix="hYF/Switzerland/mySample/2025",
    ),
    DisplayNameCase(
        name="both_ids_unparseable_falls_back_to_accession_version_with_warning",
        specimen_collector_id="hDENV1/Germany/somethingElse/myExtractedSample/2025",
        submission_id="hDENV1/Germany/somethingElse/myExtractedSample/2025",
        geo_loc_country="Switzerland",
        sample_collection_date="2025",
        expected_regular="DENV-1/Switzerland/accession.1/2025",
        expected_insdc="DENV-1/Switzerland/accession.1/2025",  # INSDC never uses regex
        expected_prefix="hYF/Switzerland/accession.1/2025",
        warning_regular=unparseable_identifier_warning,
        warning_insdc=None,  # warning is only emitted for direct (non-INSDC) submissions
        warning_prefix=unparseable_identifier_warning,
    ),
    DisplayNameCase(
        name="empty_fields_use_default_fallback",
        specimen_collector_id="hDENV1/Germany/myExtractedSample/2025",
        submission_id="hDENV1/Germany/myExtractedSample/2025",
        geo_loc_country="",
        sample_collection_date="",
        expected_regular="DENV-1/unknown/myExtractedSample/unknown",
        expected_insdc="DENV-1/unknown/accession.1/unknown",  # INSDC never uses regex
        expected_prefix="hYF/unknown/myExtractedSample/unknown",
    ),
    DisplayNameCase(
        name="custom_fallback_value_replaces_empty_fields",
        specimen_collector_id="hDENV1/Germany/myExtractedSample/2025",
        submission_id="hDENV1/Germany/myExtractedSample/2025",
        geo_loc_country="",
        sample_collection_date="",
        extra_args={"fallback_value": "another_fallback"},
        expected_regular="DENV-1/another_fallback/myExtractedSample/another_fallback",
        expected_insdc="DENV-1/another_fallback/accession.1/another_fallback",  # INSDC never uses regex
        expected_prefix="hYF/another_fallback/myExtractedSample/another_fallback",
    ),
]


def _assert_display_name_warnings(warnings: list, expected_message: str | None) -> None:
    if expected_message is None:
        assert len(warnings) == 0
    else:
        assert len(warnings) == 1
        assert warnings[0] == expected_message


input_fields = [
    "nextclade.clade",
    "geoLocCountry",
    "specimenCollectorSampleId",
    "sampleCollectionDate",
]
base_args: FunctionArgs = {
    "order": ["nextclade.clade", "geoLocCountry", "IDENTIFIER", "sampleCollectionDate"],
    "type": ["string", "string", "IDENTIFIER", "string"],
    # regex pattern constraints:
    # - Cannot start with a slash
    # - Four or three fields, separated by exactly two or three slashes
    # - Last field is a date in format YYYY, YYYY-MM, or YYYY-MM-DD
    # - Identifier is the second to last field (extracted through named capture group)
    "regex_pattern": r"^(?:[^/]+/)?[^/]+/(?P<identifier>[^/]+)/\d{4}(?:-\d{2}){0,2}$",
    "human_readable_pattern": "<any>/<any>/<identifier>/<date>",
}
insdc_args: FunctionArgs = base_args
prefix_args: FunctionArgs = {
    **base_args,
    "order": ["ARG:prefix", "geoLocCountry", "IDENTIFIER", "sampleCollectionDate"],
    "type": ["ARG:prefix", "string", "IDENTIFIER", "string"],
    "prefix": "hYF",
}


@pytest.mark.parametrize("case", display_name_cases, ids=lambda c: c.name)
def test_display_name_construction(case: DisplayNameCase) -> None:
    def input_data() -> InputMetadata:
        # make new input data each time: build_display_name mutates
        return {
            "nextclade.clade": "DENV-1",
            "geoLocCountry": case.geo_loc_country,
            "sampleCollectionDate": case.sample_collection_date,
            "specimenCollectorSampleId": case.specimen_collector_id,
        }

    test_context = replace(DEFAULT_TEST_CONTEXT, submission_id=case.submission_id)

    res = ProcessingFunctions.build_display_name(
        input_data(),
        "displayName",
        input_fields,
        base_args | case.extra_args,
        context=test_context,
        external_services=DEFAULT_EXTERNAL_SERVICES,
    )
    res_insdc = ProcessingFunctions.build_display_name(
        input_data(),
        "displayName",
        input_fields,
        insdc_args | case.extra_args,
        context=replace(test_context, group_id=test_context.insdc_ingest_group_id),
        external_services=DEFAULT_EXTERNAL_SERVICES,
    )
    res_prefix = ProcessingFunctions.build_display_name(
        input_data(),
        "displayName",
        input_fields,
        prefix_args | case.extra_args,
        context=test_context,
        external_services=DEFAULT_EXTERNAL_SERVICES,
    )

    assert res.datum == case.expected_regular
    assert res_insdc.datum == case.expected_insdc
    assert res_prefix.datum == case.expected_prefix

    _assert_display_name_warnings(res.warnings, case.warning_regular)
    _assert_display_name_warnings(res_insdc.warnings, case.warning_insdc)
    _assert_display_name_warnings(res_prefix.warnings, case.warning_prefix)


def test_call_function_converts_raw_errors_to_annotations() -> None:
    """call_function must convert RawProcessingResult string errors into ProcessingAnnotations
    with correct message and field linkage."""
    input_fields = ["myField"]
    output_field = "myField"
    args: FunctionArgs = {
        "options": ["OptionA", "OptionB"],
    }

    result = ProcessingFunctions.call_function(
        "process_options",
        args=args,
        input_data={"input": "NotAnOption"},
        output_field=output_field,
        input_fields=input_fields,
        context=DEFAULT_TEST_CONTEXT,
        external_services=DEFAULT_EXTERNAL_SERVICES,
    )

    assert result.datum is None
    assert result.warnings == []
    assert len(result.errors) == 1

    annotation = result.errors[0]
    assert "not in the list of accepted options" in annotation.message
    assert annotation.processedFields == (
        AnnotationSource(name=output_field, type=AnnotationSourceType.METADATA),
    )
    assert annotation.unprocessedFields == (
        AnnotationSource(name="myField", type=AnnotationSourceType.METADATA),
    )


SUBMISSION_PROJECT_XML = b"""<PROJECT_SET>
  <PROJECT accession="PRJEB12345">
    <TITLE>A submission project</TITLE>
    <SUBMISSION_PROJECT><SEQUENCING_PROJECT/></SUBMISSION_PROJECT>
  </PROJECT>
</PROJECT_SET>"""

UMBRELLA_PROJECT_XML = b"""<PROJECT_SET>
  <PROJECT accession="PRJEB106529">
    <TITLE>An umbrella project</TITLE>
    <UMBRELLA_PROJECT/>
    <RELATED_PROJECTS>
      <RELATED_PROJECT><PARENT_PROJECT accession="PRJEB94357"/></RELATED_PROJECT>
    </RELATED_PROJECTS>
  </PROJECT>
</PROJECT_SET>"""

BIOSAMPLE_XML = b"""<SAMPLE_SET><SAMPLE accession="SAMEA123456"/></SAMPLE_SET>"""


@dataclass
class EnaAccessionCase:
    name: str
    accession: str
    accession_type: str | None = "bioproject"
    # How ENA responds: an HTTP status code, or an exception raised by the session.
    # A list gives one status code per request, in order.
    ena_response: int | list[int] | Exception | None = None
    ena_xml: bytes = b""
    is_insdc_ingest_group: bool = False
    allowed_ncbi_accessions: frozenset[str] = frozenset()
    expected_datum: str | None = None
    expected_error: str | None = None
    expected_warning: str | None = None
    # None means ENA must not be contacted at all.
    expected_url: str | list[str] | None = None


ena_accession_cases = [
    EnaAccessionCase(
        name="public_bioproject_is_accepted",
        accession="PRJEB12345",
        ena_response=200,
        ena_xml=SUBMISSION_PROJECT_XML,
        expected_datum="PRJEB12345",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB12345",
    ),
    EnaAccessionCase(
        name="umbrella_bioproject_is_rejected",
        accession="PRJEB106529",
        ena_response=200,
        ena_xml=UMBRELLA_PROJECT_XML,
        expected_error="is an umbrella project",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB106529",
    ),
    EnaAccessionCase(
        name="public_biosample_is_accepted",
        accession="SAMEA123456",
        accession_type="biosample",
        ena_response=200,
        ena_xml=BIOSAMPLE_XML,
        expected_datum="SAMEA123456",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/SAMEA123456",
    ),
    EnaAccessionCase(
        name="ncbi_run_in_list_is_rejected",
        accession="ERR27477368,srr27477369",
        accession_type="raw_reads",
        expected_error="'SRR27477369': linking NCBI raw reads accessions is not supported",
    ),
    EnaAccessionCase(
        name="ncbi_biosample_is_rejected",
        accession="SAMN12345678",
        accession_type="biosample",
        expected_error="'SAMN12345678': linking NCBI biosample accessions is not supported",
    ),
    EnaAccessionCase(
        name="allow_listed_ncbi_run_is_accepted",
        accession="SRR27477368",
        accession_type="raw_reads",
        allowed_ncbi_accessions=frozenset({"SAMN12345678", "SRR27477368"}),
        ena_response=200,
        expected_datum="SRR27477368",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/SRR27477368",
    ),
    EnaAccessionCase(
        name="allow_listed_ncbi_biosample_is_accepted",
        accession="samn12345678",
        accession_type="biosample",
        allowed_ncbi_accessions=frozenset({"SAMN12345678", "SRR27477368"}),
        ena_response=200,
        ena_xml=BIOSAMPLE_XML,
        expected_datum="SAMN12345678",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/SAMN12345678",
    ),
    EnaAccessionCase(
        name="ncbi_run_not_on_allow_list_of_allow_listed_entry_is_rejected",
        accession="SRR27477368,SRR27477369",
        accession_type="raw_reads",
        allowed_ncbi_accessions=frozenset({"SAMN12345678", "SRR27477368"}),
        expected_error="'SRR27477369': linking NCBI raw reads accessions is not supported",
    ),
    EnaAccessionCase(
        name="ncbi_biosample_not_on_allow_list_of_allow_listed_entry_is_rejected",
        accession="SAMN87654321",
        accession_type="biosample",
        allowed_ncbi_accessions=frozenset({"SAMN12345678", "SRR27477368"}),
        expected_error="'SAMN87654321': linking NCBI biosample accessions is not supported",
    ),
    EnaAccessionCase(
        name="sra_experiment_in_raw_reads_field_is_rejected",
        accession="SRX23184375",
        accession_type="raw_reads",
        expected_error="'SRX23184375' is/are malformatted, raw reads accessions",
    ),
    EnaAccessionCase(
        name="insdc_ingested_raw_reads_list_with_sra_sample_is_accepted_unchecked",
        accession="SRR27477368, srs12345678",
        accession_type="raw_reads",
        is_insdc_ingest_group=True,
        expected_datum="SRR27477368,SRS12345678",
    ),
    EnaAccessionCase(
        name="each_raw_reads_accession_in_list_is_checked",
        accession="ERR27477368,ERR27477369",
        accession_type="raw_reads",
        ena_response=[200, 404],
        expected_datum="ERR27477368,ERR27477369",
        expected_warning="Accession 'ERR27477369' is not visible on ENA",
        expected_url=[
            "https://www.ebi.ac.uk/ena/browser/api/xml/ERR27477368",
            "https://www.ebi.ac.uk/ena/browser/api/xml/ERR27477369",
        ],
    ),
    EnaAccessionCase(
        name="sra_sample_in_raw_reads_field_is_rejected",
        accession="SRS12345678",
        accession_type="raw_reads",
        expected_error="'SRS12345678' is/are malformatted, raw reads accessions",
    ),
    EnaAccessionCase(
        name="biosample_in_bioproject_field_is_rejected",
        accession="SAMN12345678",
        expected_error="'SAMN12345678' is/are malformatted, bioproject accessions",
    ),
    EnaAccessionCase(
        name="bioproject_in_biosample_field_is_rejected",
        accession="PRJEB12345",
        accession_type="biosample",
        expected_error="'PRJEB12345' is/are malformatted, biosample accessions",
    ),
    EnaAccessionCase(
        name="comma_separated_bioprojects_are_rejected",
        accession="PRJNA591860,PRJEB106529",
        expected_error="'PRJNA591860,PRJEB106529' is/are malformatted, bioproject accessions",
    ),
    EnaAccessionCase(
        name="lowercase_accession_is_uppercased",
        accession="prjeb12345",
        ena_response=200,
        ena_xml=SUBMISSION_PROJECT_XML,
        expected_datum="PRJEB12345",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB12345",
    ),
    EnaAccessionCase(
        name="surrounding_whitespace_is_stripped",
        accession=" PRJEB12345 ",
        ena_response=200,
        ena_xml=SUBMISSION_PROJECT_XML,
        expected_datum="PRJEB12345",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB12345",
    ),
    EnaAccessionCase(
        name="invalid_accession_type_is_internal_error",
        accession="PRJEB12345",
        accession_type="nucleotide",
        expected_error="got args {'accession_type': 'nucleotide'}",
    ),
    EnaAccessionCase(
        name="missing_accession_type_is_internal_error",
        accession="PRJEB12345",
        accession_type=None,
        expected_error="requires accession_type to be one of",
    ),
    EnaAccessionCase(
        name="not_visible_accession_is_warned_about",
        accession="PRJEB99999",
        ena_response=404,
        expected_datum="PRJEB99999",
        expected_warning="is not visible on ENA",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB99999",
    ),
    EnaAccessionCase(
        name="server_error_is_warned_about",
        accession="PRJEB12345",
        ena_response=501,
        expected_datum="PRJEB12345",
        expected_warning="could not reach ENA",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB12345",
    ),
    EnaAccessionCase(
        name="exhausted_retries_are_warned_about",
        accession="PRJEB12345",
        ena_response=requests.exceptions.RetryError(),
        expected_datum="PRJEB12345",
        expected_warning="could not reach ENA",
        expected_url="https://www.ebi.ac.uk/ena/browser/api/xml/PRJEB12345",
    ),
    EnaAccessionCase(
        name="missing_accession_is_not_checked",
        accession="",
    ),
    EnaAccessionCase(
        name="insdc_ingested_accession_format_is_checked",
        accession="PRJNA123,PRJNA456",
        is_insdc_ingest_group=True,
        expected_error="'PRJNA123,PRJNA456' is/are malformatted, bioproject accessions",
    ),
]


@pytest.mark.parametrize("case", ena_accession_cases, ids=lambda c: c.name)
def test_check_ena_accession(case: EnaAccessionCase) -> None:
    external_services.ena_cache.clear()
    with mock.patch.object(external_services.ena_cache, "session") as mock_session:
        if isinstance(case.ena_response, Exception):
            mock_session.get.side_effect = case.ena_response
        elif isinstance(case.ena_response, list):
            mock_session.get.side_effect = [
                mock.MagicMock(status_code=status, content=case.ena_xml)
                for status in case.ena_response
            ]
        else:
            mock_session.get.return_value = mock.MagicMock(
                status_code=case.ena_response, content=case.ena_xml
            )

        ingest_group_id = DEFAULT_TEST_CONTEXT.insdc_ingest_group_id
        result = ProcessingFunctions.check_ena_accession(
            input_data={"accession": case.accession},
            output_field="externalAccession",
            input_fields=["externalAccession"],
            args={"accession_type": case.accession_type},
            context=replace(
                DEFAULT_TEST_CONTEXT,
                group_id=ingest_group_id if case.is_insdc_ingest_group else ingest_group_id + 1,
                allowed_ncbi_accessions=case.allowed_ncbi_accessions,
            ),
            external_services=DEFAULT_EXTERNAL_SERVICES,
        )

        assert result.datum == case.expected_datum
        if case.expected_error is None:
            assert result.errors == []
        else:
            assert len(result.errors) == 1
            assert case.expected_error in result.errors[0]
        if case.expected_warning is None:
            assert result.warnings == []
        else:
            assert len(result.warnings) == 1
            assert case.expected_warning in result.warnings[0]

        if isinstance(case.expected_url, str):
            expected_urls = [case.expected_url]
        else:
            expected_urls = case.expected_url or []
        assert [call.args[0] for call in mock_session.get.call_args_list] == expected_urls


if __name__ == "__main__":
    pytest.main()

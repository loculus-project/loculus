from factory_methods import DEFAULT_TEST_CONTEXT

from loculus_preprocessing.config import ProcessingSpec, get_config, get_processing_order
from loculus_preprocessing.datatypes import UnprocessedAfterNextclade
from loculus_preprocessing.prepro import get_output_metadata

NO_ALIGNMENT_CONFIG = "tests/no_alignment_config.yaml"


def test_raw_reads_metrics_become_typed_metadata() -> None:
    config = get_config(NO_ALIGNMENT_CONFIG, ignore_args=True)
    config.processing_spec = {
        name: ProcessingSpec(
            function="identity",
            inputs={"input": f"rawReads.{name}"},
            args={"type": type_},
            no_input=True,
        )
        for name, type_ in [
            ("readsMeanDepth", "float"),
            ("readsConsensusDisagreements", "int"),
            ("readsQ30Pct", "float"),
            ("readsCount", "int"),
        ]
    }
    config.processing_order = get_processing_order(config)
    unprocessed = UnprocessedAfterNextclade(
        metadata={},
        context=DEFAULT_TEST_CONTEXT,
        files=None,
        nextcladeMetadata=None,
        unalignedNucleotideSequences={},
        alignedNucleotideSequences={},
        nucleotideInsertions={},
        alignedAminoAcidSequences={},
        aminoAcidInsertions={},
        sequenceNameToFastaId={},
        errors=[],
        warnings=[],
        rawReadsMetrics={
            "readsMeanDepth": 812.4,
            "readsConsensusDisagreements": 0,
            "readsQ30Pct": None,
        },
    )

    metadata, errors, _ = get_output_metadata(unprocessed, config)

    assert errors == []
    assert metadata == {
        "readsMeanDepth": 812.4,
        "readsConsensusDisagreements": 0,
        "readsQ30Pct": None,
        "readsCount": None,
    }

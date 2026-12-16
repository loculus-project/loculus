package org.loculus.backend.service.query

import org.loculus.backend.types.SequenceSelector

// Sequence and gene names as _merged-reference-genomes.tpl builds them for the backend config and LAPIS

fun getNucleotideSequenceName(sequence: SequenceSelector): String =
    if (sequence.segment != null && sequence.reference != null) {
        "${sequence.segment}-${sequence.reference}"
    } else {
        sequence.reference ?: sequence.segment ?: "main"
    }

fun getGeneName(sequence: SequenceSelector): String {
    val gene = checkNotNull(sequence.gene) { "aa selector without a gene: $sequence" }
    return sequence.reference?.let { "$gene-$it" } ?: gene
}

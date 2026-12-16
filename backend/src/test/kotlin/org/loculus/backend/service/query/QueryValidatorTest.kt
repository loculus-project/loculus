package org.loculus.backend.service.query

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.loculus.backend.config.InstanceConfig
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.config.ReferenceSequence
import org.loculus.backend.config.Schema
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.MutationOperator
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType

private fun instanceConfig(nucleotideSequences: List<String>, genes: List<String>) = InstanceConfig(
    Schema(organismName = "test", metadata = emptyList()),
    ReferenceGenome(
        nucleotideSequences.map { ReferenceSequence(it, "A") },
        genes.map { ReferenceSequence(it, "A") },
    ),
)

private fun nuc(segment: String? = null, reference: String? = null) =
    SequenceSelector(SequenceType.NUCLEOTIDE, segment, reference, gene = null)

private fun aa(gene: String, reference: String? = null) =
    SequenceSelector(SequenceType.AMINO_ACID, segment = null, reference, gene)

class QueryValidatorTest {
    private val validator = QueryValidator()
    private val segmented = instanceConfig(listOf("L", "M"), listOf("NP"))

    @Test
    fun `accepts mutations for known sequences and genes`() {
        listOf(nuc(segment = "L"), aa("NP")).forEach { sequence ->
            assertDoesNotThrow(sequence.toString()) {
                validator.validate(MutationComparison(sequence, MutationOperator.HAS, listOf("A300T")), segmented)
            }
        }
    }

    @Test
    fun `rejects mutations for unknown sequences and genes`() {
        listOf(nuc(), nuc(segment = "S"), aa("GPC")).forEach { sequence ->
            assertThrows<UnprocessableEntityException>(sequence.toString()) {
                validator.validate(MutationComparison(sequence, MutationOperator.HAS, listOf("A300T")), segmented)
            }
        }
    }
}

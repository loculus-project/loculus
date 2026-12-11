package org.loculus.backend.service.query.connectors.lapis

import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.config.ReferenceSequence
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.MutationOperator
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType

private fun referenceGenome(nucleotideSequences: List<String>, genes: List<String>) = ReferenceGenome(
    nucleotideSequences.map { ReferenceSequence(it, "A") },
    genes.map { ReferenceSequence(it, "A") },
)

private fun nuc(segment: String? = null, reference: String? = null) =
    SequenceSelector(SequenceType.NUCLEOTIDE, segment, reference, gene = null)

private fun aa(gene: String?, reference: String? = null) =
    SequenceSelector(SequenceType.AMINO_ACID, segment = null, reference, gene)

class LapisQueryRendererTest {
    private val renderer = LapisQueryRenderer(referenceGenome(listOf("main"), listOf("S")))

    @Test
    fun `renders comparison operators`() {
        val cases = mapOf(
            Operator.EQUAL to "(date='2026-01-01')",
            Operator.NOT_EQUAL to "!(date='2026-01-01')",
            Operator.GREATER_THAN_OR_EQUAL to "date>=2026-01-01",
            Operator.LESS_THAN_OR_EQUAL to "date<=2026-01-01",
            Operator.GREATER_THAN to "(date>=2026-01-01 & !(date='2026-01-01'))",
            Operator.LESS_THAN to "(date<=2026-01-01 & !(date='2026-01-01'))",
        )

        cases.forEach { (operator, expected) ->
            assertThat(
                operator.name,
                renderer.render(Comparison("date", operator, listOf("2026-01-01"))),
                `is`(expected),
            )
        }
    }

    @Test
    fun `renders multi-value operators`() {
        val values = listOf("Switzerland", "Germany")

        assertThat(
            renderer.render(Comparison("country", Operator.IN, values)),
            `is`("((country='Switzerland') | (country='Germany'))"),
        )
        assertThat(
            renderer.render(Comparison("country", Operator.NOT_IN, values)),
            `is`("!((country='Switzerland') | (country='Germany'))"),
        )
    }

    @Test
    fun `renders isnull`() {
        assertThat(renderer.render(Comparison("country", Operator.IS_NULL, listOf("true"))), `is`("IsNull(country)"))
        assertThat(renderer.render(Comparison("country", Operator.IS_NULL, listOf("false"))), `is`("!IsNull(country)"))
    }

    @Test
    fun `renders nested logical operators`() {
        val node = And(
            listOf(
                Comparison("a", Operator.EQUAL, listOf("1")),
                Or(
                    listOf(
                        Comparison("b", Operator.EQUAL, listOf("2")),
                        Comparison("c", Operator.EQUAL, listOf("3")),
                    ),
                ),
            ),
        )

        assertThat(renderer.render(node), `is`("((a='1')) & (((b='2')) | ((c='3')))"))
    }

    @Test
    fun `escapes quotes and backslashes in values`() {
        assertThat(
            renderer.render(Comparison("country", Operator.EQUAL, listOf("Côte d'Ivoire"))),
            `is`("(country='Côte d\\'Ivoire')"),
        )
        assertThat(
            renderer.render(Comparison("name", Operator.EQUAL, listOf("a\\b"))),
            `is`("(name='a\\\\b')"),
        )
    }

    @Test
    fun `renders mutation operators`() {
        val mutations = listOf("D614G", "N501Y")

        assertThat(
            renderer.render(MutationComparison(nuc(), MutationOperator.HAS, listOf("A300T"))),
            `is`("A300T"),
        )
        assertThat(
            renderer.render(MutationComparison(aa("S"), MutationOperator.HAS_ALL, mutations)),
            `is`("(S:D614G & S:N501Y)"),
        )
        assertThat(
            renderer.render(MutationComparison(aa("S"), MutationOperator.HAS_ANY, mutations)),
            `is`("(S:D614G | S:N501Y)"),
        )
        assertThat(
            renderer.render(MutationComparison(aa("S"), MutationOperator.HAS_NONE, mutations)),
            `is`("!(S:D614G | S:N501Y)"),
        )
    }

    @Test
    fun `renders mutations for segmented and multi-reference organisms`() {
        val renderer = LapisQueryRenderer(referenceGenome(listOf("L-ref1", "L-ref2", "M"), listOf("GPC-ref1", "NP")))

        assertThat(
            renderer.render(MutationComparison(nuc(segment = "M"), MutationOperator.HAS, listOf("A300T"))),
            `is`("M:A300T"),
        )
        assertThat(
            renderer.render(MutationComparison(nuc("L", "ref1"), MutationOperator.HAS, listOf("A300T"))),
            `is`("L-ref1:A300T"),
        )
        assertThat(
            renderer.render(MutationComparison(aa("GPC", "ref1"), MutationOperator.HAS, listOf("D614G"))),
            `is`("GPC-ref1:D614G"),
        )
    }

    @Test
    fun `rejects mutations for unknown sequences and genes`() {
        val segmented = LapisQueryRenderer(referenceGenome(listOf("L", "M"), listOf("NP")))
        val cases = listOf(
            nuc(),
            nuc(segment = "S"),
            aa(gene = null),
            aa("GPC"),
        )

        cases.forEach { sequence ->
            assertThrows<UnprocessableEntityException>(sequence.toString()) {
                segmented.render(MutationComparison(sequence, MutationOperator.HAS, listOf("A300T")))
            }
        }
    }
}

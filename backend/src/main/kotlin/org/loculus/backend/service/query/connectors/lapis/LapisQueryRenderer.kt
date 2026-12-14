package org.loculus.backend.service.query.connectors.lapis

import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.MutationOperator
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType

// LAPIS has no escaping outside quotes, and inequality values must be unquoted
private val UNQUOTED_VALUE = Regex("[A-Za-z0-9_.*-]+")

class LapisQueryRenderer(private val referenceGenome: ReferenceGenome) {
    fun render(node: QueryNode): String = when (node) {
        is And -> node.children.joinToString(" & ") { "(${render(it)})" }
        is Or -> node.children.joinToString(" | ") { "(${render(it)})" }
        is Comparison -> renderComparison(node)
        is MutationComparison -> renderMutationComparison(node)
    }

    private fun renderComparison(node: Comparison): String {
        val field = node.field
        val value by lazy { node.values.first() }
        return when (node.operator) {
            Operator.EQUAL -> renderEquals(field, value)
            Operator.NOT_EQUAL -> "!${renderEquals(field, value)}"
            Operator.GREATER_THAN_OR_EQUAL -> "$field>=${unquoted(value)}"
            Operator.LESS_THAN_OR_EQUAL -> "$field<=${unquoted(value)}"
            Operator.GREATER_THAN -> "($field>=${unquoted(value)} & !${renderEquals(field, value)})"
            Operator.LESS_THAN -> "($field<=${unquoted(value)} & !${renderEquals(field, value)})"
            Operator.IN -> renderIn(field, node.values)
            Operator.NOT_IN -> "!${renderIn(field, node.values)}"
            Operator.IS_NULL -> renderIsNull(field)
            Operator.IS_NOT_NULL -> "!${renderIsNull(field)}"
        }
    }

    private fun renderMutationComparison(node: MutationComparison): String {
        val prefix = renderMutationPrefix(node.sequence)
        val mutations = node.values.map { "$prefix$it" }
        return when (node.operator) {
            MutationOperator.HAS -> mutations.single()
            MutationOperator.HAS_ALL -> mutations.joinToString(" & ", prefix = "(", postfix = ")")
            MutationOperator.HAS_ANY -> mutations.joinToString(" | ", prefix = "(", postfix = ")")
            MutationOperator.HAS_NONE -> "!" + mutations.joinToString(" | ", prefix = "(", postfix = ")")
        }
    }

    private fun renderMutationPrefix(sequence: SequenceSelector): String = when (sequence.type) {
        SequenceType.NUCLEOTIDE -> {
            val name = nucleotideSequenceName(sequence)
            if (referenceGenome.nucleotideSequences.size == 1) "" else "$name:"
        }

        SequenceType.AMINO_ACID -> "${geneName(sequence)}:"
    }

    private fun nucleotideSequenceName(sequence: SequenceSelector): String {
        val names = referenceGenome.nucleotideSequences.map { it.name }
        if (sequence.segment == null && sequence.reference == null && names.size > 1) {
            throw UnprocessableEntityException(
                "q: nuc needs a segment for this organism, e.g. nuc[seg:${names.first()}]. " +
                    "Available: ${names.joinToString()}",
            )
        }
        val name = if (sequence.segment != null && sequence.reference != null) {
            "${sequence.segment}-${sequence.reference}"
        } else {
            sequence.reference ?: sequence.segment ?: "main"
        }
        if (name !in names) {
            throw UnprocessableEntityException(
                "q: No nucleotide sequence matches ${describe(sequence)}. Available: ${names.joinToString()}",
            )
        }
        return name
    }

    private fun geneName(sequence: SequenceSelector): String {
        val names = referenceGenome.genes.map { it.name }
        val gene = sequence.gene ?: throw UnprocessableEntityException(
            "q: aa needs a gene, e.g. aa[gene:${names.firstOrNull() ?: "S"}]. Available: ${names.joinToString()}",
        )
        val name = sequence.reference?.let { "$gene-$it" } ?: gene
        if (name !in names) {
            throw UnprocessableEntityException(
                "q: No gene matches ${describe(sequence)}. Available: ${names.joinToString()}",
            )
        }
        return name
    }

    private fun describe(sequence: SequenceSelector): String {
        val prefix = if (sequence.type == SequenceType.NUCLEOTIDE) "nuc" else "aa"
        val keys = listOf("seg" to sequence.segment, "ref" to sequence.reference, "gene" to sequence.gene)
        return prefix + keys.filter { it.second != null }.joinToString("") { "[${it.first}:${it.second}]" }
    }

    private fun renderEquals(field: String, value: String) = "($field='${escape(value)}')"

    private fun renderIn(field: String, values: List<String>) =
        values.joinToString(" | ", prefix = "(", postfix = ")") { renderEquals(field, it) }

    private fun renderIsNull(field: String) = "IsNull($field)"

    private fun unquoted(value: String) = value.takeIf { UNQUOTED_VALUE.matches(it) }
        ?: throw UnprocessableEntityException("q: $value cannot be used with an inequality operator")

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")
}

package org.loculus.backend.service.query

import kotlinx.datetime.LocalDate
import org.loculus.backend.config.InstanceConfig
import org.loculus.backend.config.MetadataType
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType
import org.springframework.stereotype.Component

private val INEQUALITY_OPERATORS = setOf(
    Operator.LESS_THAN,
    Operator.LESS_THAN_OR_EQUAL,
    Operator.GREATER_THAN,
    Operator.GREATER_THAN_OR_EQUAL,
)

private val INEQUALITY_TYPES = setOf(
    MetadataType.INTEGER,
    MetadataType.FLOAT,
    MetadataType.NUMBER,
    MetadataType.DATE,
    MetadataType.TIMESTAMP,
)

@Component
class QueryValidator {
    fun validate(node: QueryNode, instanceConfig: InstanceConfig) {
        val types = instanceConfig.schema.queryMetadata.associate { it.name to it.type }
        validateNode(node, types, instanceConfig.referenceGenome)
    }

    private fun validateNode(node: QueryNode, types: Map<String, MetadataType>, referenceGenome: ReferenceGenome) {
        when (node) {
            is And -> node.children.forEach { validateNode(it, types, referenceGenome) }
            is Or -> node.children.forEach { validateNode(it, types, referenceGenome) }
            is Comparison -> validateComparison(node, types)
            is MutationComparison -> validateMutationComparison(node, referenceGenome)
        }
    }

    private fun validateComparison(node: Comparison, types: Map<String, MetadataType>) {
        val type = types[node.field]
            ?: throw UnprocessableEntityException(
                "q: Invalid field: ${node.field}, possible values are: ${types.keys}",
            )

        if (node.operator in INEQUALITY_OPERATORS && type !in INEQUALITY_TYPES) {
            throw UnprocessableEntityException(
                "q: ${node.field} has type $type, which does not support inequality operators",
            )
        }
        node.values.forEach { validateValue(node, type, it) }
    }

    private fun validateValue(node: Comparison, type: MetadataType, value: String) {
        val parses = when (type) {
            MetadataType.INTEGER, MetadataType.TIMESTAMP -> value.toLongOrNull() != null
            MetadataType.FLOAT, MetadataType.NUMBER -> value.toDoubleOrNull() != null
            MetadataType.DATE -> isDate(value)
            MetadataType.BOOLEAN -> value.toBooleanStrictOrNull() != null
            MetadataType.STRING, MetadataType.AUTHORS -> true
        }
        if (!parses) {
            throw UnprocessableEntityException("q: Invalid value for ${node.field} (type $type): $value")
        }
    }

    private fun validateMutationComparison(node: MutationComparison, referenceGenome: ReferenceGenome) {
        val sequence = node.sequence
        when (sequence.type) {
            SequenceType.NUCLEOTIDE -> {
                val names = referenceGenome.nucleotideSequences.map { it.name }
                if (sequence.segment == null && sequence.reference == null && names.size > 1) {
                    throw UnprocessableEntityException(
                        "q: nuc needs a segment for this organism, e.g. nuc[seg:${names.first()}]. " +
                            "Available: ${names.joinToString()}",
                    )
                }
                if (getNucleotideSequenceName(sequence) !in names) {
                    throw UnprocessableEntityException(
                        "q: No nucleotide sequence matches ${describe(sequence)}. Available: ${names.joinToString()}",
                    )
                }
            }

            SequenceType.AMINO_ACID -> {
                val names = referenceGenome.genes.map { it.name }
                if (getGeneName(sequence) !in names) {
                    throw UnprocessableEntityException(
                        "q: No gene matches ${describe(sequence)}. Available: ${names.joinToString()}",
                    )
                }
            }
        }
    }

    private fun describe(sequence: SequenceSelector): String {
        val prefix = if (sequence.type == SequenceType.NUCLEOTIDE) "nuc" else "aa"
        val keys = listOf("seg" to sequence.segment, "ref" to sequence.reference, "gene" to sequence.gene)
        return prefix + keys.filter { it.second != null }.joinToString("") { "[${it.first}:${it.second}]" }
    }

    private fun isDate(value: String): Boolean = try {
        LocalDate.parse(value)
        true
    } catch (e: IllegalArgumentException) {
        false
    }
}

package org.loculus.backend.service.query

import kotlinx.datetime.LocalDate
import org.loculus.backend.config.InstanceConfig
import org.loculus.backend.config.MetadataType
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode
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
        validateNode(node, types)
    }

    private fun validateNode(node: QueryNode, types: Map<String, MetadataType>) {
        when (node) {
            is And -> node.children.forEach { validateNode(it, types) }
            is Or -> node.children.forEach { validateNode(it, types) }
            is Comparison -> validateComparison(node, types)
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

    private fun isDate(value: String): Boolean = try {
        LocalDate.parse(value)
        true
    } catch (e: IllegalArgumentException) {
        false
    }
}

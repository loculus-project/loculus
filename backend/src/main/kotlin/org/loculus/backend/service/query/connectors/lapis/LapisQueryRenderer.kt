package org.loculus.backend.service.query.connectors.lapis

import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode

class LapisQueryRenderer {
    fun render(node: QueryNode): String = when (node) {
        is And -> node.children.joinToString(" & ") { "(${render(it)})" }
        is Or -> node.children.joinToString(" | ") { "(${render(it)})" }
        is Comparison -> renderComparison(node)
    }

    private fun renderComparison(node: Comparison): String {
        val field = node.field
        val value = node.values.first()
        return when (node.operator) {
            Operator.EQUAL -> equal(field, value)
            Operator.NOT_EQUAL -> "!${equal(field, value)}"
            Operator.GREATER_THAN_OR_EQUAL -> "$field>=$value"
            Operator.LESS_THAN_OR_EQUAL -> "$field<=$value"
            Operator.GREATER_THAN -> "($field>=$value & !${equal(field, value)})"
            Operator.LESS_THAN -> "($field<=$value & !${equal(field, value)})"
            Operator.IN -> anyEqual(field, node.values)
            Operator.NOT_IN -> "!${anyEqual(field, node.values)}"
            Operator.IS_NULL -> if (value.toBoolean()) isnull(field) else "!${isnull(field)}"
        }
    }

    private fun equal(field: String, value: String) = "($field='${escape(value)}')"

    private fun anyEqual(field: String, values: List<String>) =
        values.joinToString(" | ", prefix = "(", postfix = ")") { equal(field, it) }

    private fun isnull(field: String) = "IsNull($field)"

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")
}

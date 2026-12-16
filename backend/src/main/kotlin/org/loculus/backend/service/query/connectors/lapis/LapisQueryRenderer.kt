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
        val value by lazy { node.values.first() }
        return when (node.operator) {
            Operator.EQUAL -> renderEquals(field, value)
            Operator.NOT_EQUAL -> "!${renderEquals(field, value)}"
            Operator.GREATER_THAN_OR_EQUAL -> "$field>=$value"
            Operator.LESS_THAN_OR_EQUAL -> "$field<=$value"
            Operator.GREATER_THAN -> "($field>=$value & !${renderEquals(field, value)})"
            Operator.LESS_THAN -> "($field<=$value & !${renderEquals(field, value)})"
            Operator.IN -> renderIn(field, node.values)
            Operator.NOT_IN -> "!${renderIn(field, node.values)}"
            Operator.IS_NULL -> renderIsNull(field)
            Operator.IS_NOT_NULL -> "!${renderIsNull(field)}"
        }
    }

    private fun renderEquals(field: String, value: String) = "($field='${escape(value)}')"

    private fun renderIn(field: String, values: List<String>) =
        values.joinToString(" | ", prefix = "(", postfix = ")") { renderEquals(field, it) }

    private fun renderIsNull(field: String) = "IsNull($field)"

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("'", "\\'")
}

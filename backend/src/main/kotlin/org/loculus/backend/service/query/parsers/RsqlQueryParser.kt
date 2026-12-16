package org.loculus.backend.service.query.parsers

import cz.jirutka.rsql.parser.RSQLParser
import cz.jirutka.rsql.parser.RSQLParserException
import cz.jirutka.rsql.parser.ast.AndNode
import cz.jirutka.rsql.parser.ast.ComparisonNode
import cz.jirutka.rsql.parser.ast.ComparisonOperator
import cz.jirutka.rsql.parser.ast.Node
import cz.jirutka.rsql.parser.ast.OrNode
import cz.jirutka.rsql.parser.ast.RSQLOperators
import org.loculus.backend.errors.BadRequestException
import org.loculus.backend.service.query.QueryParser
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode
import org.springframework.stereotype.Component

@Component
class RsqlQueryParser : QueryParser<String> {
    private val operators = mapOf(
        RSQLOperators.EQUAL to Operator.EQUAL,
        RSQLOperators.NOT_EQUAL to Operator.NOT_EQUAL,
        RSQLOperators.LESS_THAN to Operator.LESS_THAN,
        RSQLOperators.LESS_THAN_OR_EQUAL to Operator.LESS_THAN_OR_EQUAL,
        RSQLOperators.GREATER_THAN to Operator.GREATER_THAN,
        RSQLOperators.GREATER_THAN_OR_EQUAL to Operator.GREATER_THAN_OR_EQUAL,
        RSQLOperators.IN to Operator.IN,
        RSQLOperators.NOT_IN to Operator.NOT_IN,
        ComparisonOperator("=isnull=") to Operator.IS_NULL,
    )

    private val parser = RSQLParser(operators.keys)

    override fun parse(input: String): QueryNode {
        val node = try {
            parser.parse(input)
        } catch (e: RSQLParserException) {
            val message = (e.cause?.message ?: e.message).orEmpty().lineSequence().first()
            throw BadRequestException("q: $message")
        }
        return toQueryNode(node)
    }

    private fun toQueryNode(node: Node): QueryNode = when (node) {
        is AndNode -> And(node.children.map(::toQueryNode))

        is OrNode -> Or(node.children.map(::toQueryNode))

        is ComparisonNode -> {
            val operator = operators.getValue(node.operator)
            if (operator == Operator.IS_NULL) {
                val isNull = node.arguments.first().toBooleanStrictOrNull()
                    ?: throw BadRequestException("q: =isnull= must be a true/false value")
                Comparison(node.selector, if (isNull) Operator.IS_NULL else Operator.IS_NOT_NULL, emptyList())
            } else {
                Comparison(node.selector, operator, node.arguments)
            }
        }

        else -> throw IllegalStateException("Unexpected RSQL node: $node")
    }
}

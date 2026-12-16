package org.loculus.backend.service.query.parsers

import cz.jirutka.rsql.parser.RSQLParser
import cz.jirutka.rsql.parser.RSQLParserException
import cz.jirutka.rsql.parser.ast.AndNode
import cz.jirutka.rsql.parser.ast.Arity
import cz.jirutka.rsql.parser.ast.ComparisonNode
import cz.jirutka.rsql.parser.ast.ComparisonOperator
import cz.jirutka.rsql.parser.ast.Node
import cz.jirutka.rsql.parser.ast.OrNode
import cz.jirutka.rsql.parser.ast.RSQLOperators
import org.loculus.backend.errors.BadRequestException
import org.loculus.backend.service.query.QueryParser
import org.loculus.backend.types.And
import org.loculus.backend.types.Comparison
import org.loculus.backend.types.MutationComparison
import org.loculus.backend.types.MutationOperator
import org.loculus.backend.types.Operator
import org.loculus.backend.types.Or
import org.loculus.backend.types.QueryNode
import org.loculus.backend.types.SequenceSelector
import org.loculus.backend.types.SequenceType
import org.springframework.stereotype.Component

private val SEQUENCE_TYPES = mapOf("nuc" to SequenceType.NUCLEOTIDE, "aa" to SequenceType.AMINO_ACID)

private val ALLOWED_SELECTOR_KEYS = mapOf(
    SequenceType.NUCLEOTIDE to listOf("seg", "ref"),
    SequenceType.AMINO_ACID to listOf("gene", "ref", "seg"),
)

private val SELECTOR_KEY = Regex("""\[([^\[\]:]+):([^\[\]]+)]""")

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

    private val mutationOperators = mapOf(
        ComparisonOperator("=has=") to MutationOperator.HAS,
        ComparisonOperator("=hasall=", Arity.of(1, Int.MAX_VALUE)) to MutationOperator.HAS_ALL,
        ComparisonOperator("=hasany=", Arity.of(1, Int.MAX_VALUE)) to MutationOperator.HAS_ANY,
        ComparisonOperator("=hasnone=", Arity.of(1, Int.MAX_VALUE)) to MutationOperator.HAS_NONE,
    )

    private val parser = RSQLParser(operators.keys + mutationOperators.keys)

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

        is ComparisonNode -> if (isSequenceSelector(node.selector)) {
            toMutationComparison(node)
        } else {
            toComparison(node)
        }

        else -> throw IllegalStateException("Unexpected RSQL node: $node")
    }

    private fun toComparison(node: ComparisonNode): Comparison {
        val operator = operators[node.operator]
            ?: throw BadRequestException("q: ${node.operator} can only be used with nuc or aa")
        if (operator == Operator.IS_NULL) {
            val isNull = node.arguments.first().toBooleanStrictOrNull()
                ?: throw BadRequestException("q: =isnull= must be a true/false value")
            return Comparison(node.selector, if (isNull) Operator.IS_NULL else Operator.IS_NOT_NULL, emptyList())
        }
        return Comparison(node.selector, operator, node.arguments)
    }

    private fun toMutationComparison(node: ComparisonNode): MutationComparison {
        val operator = mutationOperators[node.operator]
            ?: throw BadRequestException(
                "q: ${node.selector} can only be used with ${mutationOperators.keys.joinToString(", ")}",
            )
        return MutationComparison(parseSequenceSelector(node.selector), operator, node.arguments)
    }

    private fun isSequenceSelector(selector: String) =
        SEQUENCE_TYPES.keys.any { selector == it || selector.startsWith("$it[") }

    private fun parseSequenceSelector(selector: String): SequenceSelector {
        val prefix = selector.substringBefore("[")
        val type = SEQUENCE_TYPES.getValue(prefix)
        val brackets = selector.removePrefix(prefix)
        val matches = SELECTOR_KEY.findAll(brackets).toList()
        if (matches.joinToString("") { it.value } != brackets) {
            throw BadRequestException("q: Invalid selector $selector, expected e.g. $prefix[key:value]")
        }

        val allowedKeys = ALLOWED_SELECTOR_KEYS.getValue(type)
        val keys = mutableMapOf<String, String>()
        for (match in matches) {
            val (key, value) = match.destructured
            if (key !in allowedKeys) {
                throw BadRequestException("q: Invalid key $key in $selector, allowed keys are: $allowedKeys")
            }
            if (keys.put(key, value) != null) {
                throw BadRequestException("q: Key $key is repeated in $selector")
            }
        }
        if (type == SequenceType.AMINO_ACID && "gene" !in keys) {
            throw BadRequestException("q: aa needs a gene, e.g. aa[gene:S]")
        }
        return SequenceSelector(type, segment = keys["seg"], reference = keys["ref"], gene = keys["gene"])
    }
}

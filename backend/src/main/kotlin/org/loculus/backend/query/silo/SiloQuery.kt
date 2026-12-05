package org.loculus.backend.query.silo

import org.loculus.backend.query.filter.And
import org.loculus.backend.query.filter.BooleanEquals
import org.loculus.backend.query.filter.DateBetween
import org.loculus.backend.query.filter.DateEquals
import org.loculus.backend.query.filter.Filter
import org.loculus.backend.query.filter.FloatBetween
import org.loculus.backend.query.filter.FloatEquals
import org.loculus.backend.query.filter.HasMutation
import org.loculus.backend.query.filter.InsertionContains
import org.loculus.backend.query.filter.IntBetween
import org.loculus.backend.query.filter.IntEquals
import org.loculus.backend.query.filter.IsNull
import org.loculus.backend.query.filter.LineageIn
import org.loculus.backend.query.filter.Maybe
import org.loculus.backend.query.filter.NOf
import org.loculus.backend.query.filter.Not
import org.loculus.backend.query.filter.Or
import org.loculus.backend.query.filter.StringEquals
import org.loculus.backend.query.filter.StringRegex
import org.loculus.backend.query.filter.SymbolEquals
import org.loculus.backend.query.filter.True
import org.loculus.backend.query.request.Endpoint
import org.loculus.backend.query.request.OrderDirection
import org.loculus.backend.query.request.QueryBadRequestException
import org.loculus.backend.query.request.QueryRequest
import org.loculus.backend.query.schema.QuerySchema
import org.loculus.backend.query.schema.SequenceSchema
import org.loculus.backend.query.schema.SequenceType
import java.time.LocalDate

/**
 * Renders a parsed [QueryRequest] as a SaneQL query for SILO 0.14.3's `POST /query`, the language LAPIS itself
 * sends to SILO since 0.8.4. [Filter] already has SILO 0.14.3's semantics (`!` is a set complement there too), so
 * every node maps to one SaneQL expression.
 *
 * Aggregated, mutation and insertion results come back unordered and unlimited: the caller orders and pages them
 * with the engine's own output code, so both back ends share it. Details are ordered and paged in SILO.
 */
object SiloQuery {
    const val TABLE = "default"

    fun render(request: QueryRequest, schema: QuerySchema): String {
        val filtered = if (request.filter == True) TABLE else "$TABLE.filter(${filter(request.filter, schema)})"
        return when (request.endpoint) {
            Endpoint.AGGREGATED -> filtered + groupBy(request.fields)

            Endpoint.DETAILS -> filtered + detailsSteps(request, schema)

            Endpoint.NUCLEOTIDE_MUTATIONS ->
                "$filtered.mutations(minProportion:=${float(request.minProportion)})"

            Endpoint.AMINO_ACID_MUTATIONS ->
                "$filtered.aminoAcidMutations(minProportion:=${float(request.minProportion)})"

            Endpoint.NUCLEOTIDE_INSERTIONS -> "$filtered.insertions()"

            Endpoint.AMINO_ACID_INSERTIONS -> "$filtered.aminoAcidInsertions()"

            else -> throw QueryBadRequestException("${request.endpoint.routeName} is not served from SILO")
        }
    }

    fun filter(filter: Filter, schema: QuerySchema): String = Renderer(schema).render(filter)

    private fun groupBy(fields: List<String>) = if (fields.isEmpty()) {
        ".groupBy({count:=count()})"
    } else {
        ".groupBy({count:=count()}, {${fields.joinToString(", ") { id(it) }}})"
    }

    private fun detailsSteps(request: QueryRequest, schema: QuerySchema): String = buildString {
        if (request.orderBy.isNotEmpty()) {
            append(".orderBy({")
            append(
                request.orderBy.joinToString(", ") {
                    if (it.direction == OrderDirection.DESCENDING) "desc(${id(it.field)})" else id(it.field)
                },
            )
            append("})")
        }
        request.random?.let { append(if (it.seed == null) ".randomize()" else ".randomize(seed:=${it.seed})") }
        if (request.offset > 0) append(".offset(${request.offset})")
        request.limit?.let { append(".limit($it)") }
        val fields = request.fields.ifEmpty { schema.metadata.map { it.name } }
        append(".project({${fields.joinToString(", ") { id(it) }}})")
    }

    private class Renderer(schema: QuerySchema) {
        private val sequences: Map<Int, SequenceSchema> = schema.allSequences().associateBy { it.index }

        fun render(filter: Filter): String = when (filter) {
            True -> "true"

            is And -> if (filter.children.isEmpty()) "true" else filter.children.joinToString(" && ") { group(it) }

            is Or -> if (filter.children.isEmpty()) "false" else filter.children.joinToString(" || ") { group(it) }

            is Not -> "!(${render(filter.child)})"

            is NOf -> "nOf(${filter.n}, {${filter.children.joinToString(", ") { render(it) }}}" +
                (if (filter.exactly) ", matchExactly:=true)" else ")")

            is Maybe -> "maybe(${render(filter.child)})"

            is StringEquals -> filter.value?.let { "${id(filter.field)} = ${str(it)}" } ?: isNull(filter.field)

            is StringRegex -> "${id(filter.field)}.like(${str(filter.pattern)})"

            is IntEquals -> filter.value?.let { "${id(filter.field)} = $it" } ?: isNull(filter.field)

            is IntBetween -> range(filter.field, filter.from?.toString(), filter.to?.toString())

            is FloatEquals -> filter.value?.let { "${id(filter.field)} = ${float(it)}" } ?: isNull(filter.field)

            // between() excludes a float upper bound in SILO 0.14.3, so always compare explicitly
            is FloatBetween -> range(filter.field, filter.from?.let(::float), filter.to?.let(::float))

            is DateEquals -> filter.value?.let { "${id(filter.field)} = ${date(it)}" } ?: isNull(filter.field)

            is DateBetween -> range(filter.field, filter.from?.let(::date), filter.to?.let(::date))

            is BooleanEquals -> filter.value?.let { "${id(filter.field)} = $it" } ?: isNull(filter.field)

            is IsNull -> isNull(filter.field)

            is LineageIn -> when {
                filter.lineages == null -> isNull(filter.field)
                filter.lineages.isEmpty() -> "false"
                else -> "${id(filter.field)}.in({${filter.lineages.sorted().joinToString(", ") { str(it) }}})"
            }

            is SymbolEquals -> sequenceCall(
                filter.sequenceIndex,
                "nucleotideEquals",
                "aminoAcidEquals",
                "position:=${filter.position}, symbol:=${str(symbol(filter.sequenceIndex, filter.symbolIndex))}",
            )

            is HasMutation -> sequenceCall(
                filter.sequenceIndex,
                "hasMutation",
                "hasAAMutation",
                "position:=${filter.position}",
            )

            is InsertionContains -> sequenceCall(
                filter.sequenceIndex,
                "insertionContains",
                "aminoAcidInsertionContains",
                "position:=${filter.position}, value:=${str(filter.regex)}",
            )
        }

        private fun group(filter: Filter) = when (filter) {
            is And, is Or -> "(${render(filter)})"
            else -> render(filter)
        }

        private fun sequence(index: Int) = sequences[index] ?: error("unknown sequence index $index")

        private fun symbol(sequenceIndex: Int, symbolIndex: Int) =
            sequence(sequenceIndex).alphabet.symbols[symbolIndex].toString()

        private fun sequenceCall(index: Int, nucleotide: String, aminoAcid: String, args: String): String {
            val sequence = sequence(index)
            val name = if (sequence.type == SequenceType.NUCLEOTIDE) nucleotide else aminoAcid
            return "$name($args, sequenceName:=${str(sequence.name)})"
        }

        /** inclusive bounds, nulls excluded; no bound at all still excludes nulls */
        private fun range(field: String, from: String?, to: String?) = when {
            from != null && to != null -> "(${id(field)} >= $from && ${id(field)} <= $to)"
            from != null -> "${id(field)} >= $from"
            to != null -> "${id(field)} <= $to"
            else -> "isNotNull(${id(field)})"
        }

        private fun isNull(field: String) = "isNull(${id(field)})"
    }

    private val PLAIN_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun id(name: String) = if (PLAIN_IDENTIFIER.matches(name)) name else "\"" + name.replace("\"", "\"\"") + "\""

    fun str(value: String) = "'" + value.replace("'", "''") + "'"

    private fun float(value: Double) = value.toBigDecimal().toPlainString()

    private fun date(epochDay: Int) = "'${LocalDate.ofEpochDay(epochDay.toLong())}'::date"
}

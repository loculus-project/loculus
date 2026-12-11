package org.loculus.backend.types

import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import org.springframework.core.convert.converter.Converter
import org.springframework.stereotype.Component

data class QueryParams(
    @field:Valid
    val organism: Organism,
    val q: QueryNode?,
    @field:Min(0)
    val limit: Int?,
    @field:Min(0)
    val offset: Int?,
    val sort: Sort?,
    val fields: List<String>?,
    val format: QueryFormat,
    val includePreviousVersions: Boolean,
    val includeRevocations: Boolean,
)

enum class QueryFormat(val value: String) {
    JSON("json"),
    CSV("csv"),
    TSV("tsv"),
}

@Component
class QueryFormatConverter : Converter<String, QueryFormat> {
    override fun convert(source: String): QueryFormat = QueryFormat.entries.firstOrNull {
        it.value.equals(source, ignoreCase = true)
    }
        ?: throw IllegalArgumentException("Unknown format: $source")
}

data class Sort(val field: String, val descending: Boolean)

@Component
class SortConverter : Converter<String, Sort> {
    override fun convert(source: String) = Sort(field = source.removePrefix("-"), descending = source.startsWith("-"))
}

sealed interface QueryNode

data class And(val children: List<QueryNode>) : QueryNode

data class Or(val children: List<QueryNode>) : QueryNode

data class Comparison(val field: String, val operator: Operator, val values: List<String>) : QueryNode

enum class Operator {
    EQUAL,
    NOT_EQUAL,
    LESS_THAN,
    LESS_THAN_OR_EQUAL,
    GREATER_THAN,
    GREATER_THAN_OR_EQUAL,
    IN,
    NOT_IN,
    IS_NULL,
    IS_NOT_NULL,
}

data class MutationComparison(
    val sequence: SequenceSelector,
    val operator: MutationOperator,
    val values: List<String>,
) : QueryNode

data class SequenceSelector(val type: SequenceType, val segment: String?, val reference: String?, val gene: String?)

enum class SequenceType {
    NUCLEOTIDE,
    AMINO_ACID,
}

enum class MutationOperator {
    HAS,
    HAS_ALL,
    HAS_ANY,
    HAS_NONE,
}

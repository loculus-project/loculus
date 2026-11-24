package org.loculus.backend.types

import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import org.loculus.backend.service.query.QueryNode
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

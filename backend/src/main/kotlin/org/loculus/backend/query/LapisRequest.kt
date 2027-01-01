package org.loculus.backend.query

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

class LapisException(message: String, val status: Int = 400) : RuntimeException(message)

data class OrderBy(val field: String, val descending: Boolean)

private val CONTROL_PARAMETERS = setOf(
    "fields", "orderBy", "limit", "offset", "minProportion", "dataFormat", "downloadAsFile", "downloadFileBasename",
    "compression", "fastaHeaderTemplate", "advancedQuery", "nucleotideMutations", "aminoAcidMutations",
    "nucleotideInsertions", "aminoAcidInsertions", "segments",
)

/**
 * A LAPIS request: the parameters of a GET query string or form, or of a JSON body, each as a list of values
 * (repeated parameters, or the elements of a JSON array). A single JSON null is kept as null.
 */
class LapisRequest(val params: Map<String, List<Any?>>, private val data: OrganismData) {
    private val schema = data.schema

    /** list parameters; in a query string they may also be comma-separated */
    private fun strings(name: String) = params[name].orEmpty().filterNotNull()
        .flatMap { value -> if (value is String) value.split(',') else listOf(value.toString()) }
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    private fun single(name: String) = params[name]?.firstOrNull()?.toString()?.takeIf { it.isNotEmpty() }

    private fun count(name: String) = single(name)?.let {
        it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw LapisException("$name must be a whole number >= 0, not '$it'")
    }

    val fields: List<String> = strings("fields")
    val limit = count("limit")
    val offset = count("offset") ?: 0
    val minProportion = single("minProportion")?.let {
        it.toDoubleOrNull() ?: throw LapisException("minProportion must be a number, not '$it'")
    } ?: 0.05
    val dataFormat = single("dataFormat")?.uppercase()
    val downloadAsFile = single("downloadAsFile") == "true"
    val downloadFileBasename = single("downloadFileBasename")
    val compression = single("compression")?.lowercase()
    val fastaHeaderTemplate = single("fastaHeaderTemplate")

    /** for sequence downloads without a sequence in the path: which ones */
    val segments = strings("segments")

    @Suppress("UNCHECKED_CAST")
    val orderBy: List<OrderBy> = params["orderBy"].orEmpty().filterNotNull().flatMap { item ->
        when (item) {
            is Map<*, *> -> listOf(OrderBy(item["field"].toString(), item["type"] == "descending"))
            else -> item.toString().split(',').filter { it.isNotBlank() }.map { OrderBy(it.trim(), false) }
        }
    }

    /**
     * the rows that the top-level equality, mutation and insertion filters allow, each from an index: the query only
     * tests the rows of the most selective one
     */
    val candidates = mutableListOf<() -> IntArray>()

    var filtersNothing = false
        private set

    val filter: (Row) -> Boolean = buildFilter()

    fun fieldOf(name: String) = schema.field(name)
        ?: throw LapisException("Unknown field: '$name', known values are ${schema.fields.map { it.name }}")

    fun checkFields(names: Collection<String>) = names.forEach { fieldOf(it) }

    private fun buildFilter(): (Row) -> Boolean {
        val conditions = mutableListOf<(Row) -> Boolean>()
        for ((name, rawValues) in params) {
            if (name in CONTROL_PARAMETERS) continue
            conditions += metadataCondition(name, rawValues)
        }
        val sequenceFilters =
            strings("nucleotideMutations").map { Triple(it, true, mutationCondition(it, data.nucleotide, true)) } +
                strings("aminoAcidMutations").map { Triple(it, false, mutationCondition(it, data.aminoAcid, false)) } +
                strings("nucleotideInsertions").map { Triple(it, true, insertionCondition(it, true)) } +
                strings("aminoAcidInsertions").map { Triple(it, false, insertionCondition(it, false)) }
        for ((text, isNucleotide, test) in sequenceFilters) {
            conditions += { row -> test(if (isNucleotide) row.nucleotide else row.aminoAcid) }
            candidates += { data.rowsWhoseSequences(isNucleotide, text, test) }
        }
        single("advancedQuery")?.let { conditions += AdvancedQueryParser(it, this).parse() }
        filtersNothing = conditions.isEmpty()
        return { row -> conditions.all { it(row) } }
    }

    private fun metadataCondition(name: String, rawValues: List<Any?>): (Row) -> Boolean {
        schema.field(name)?.let { field ->
            val accepted = acceptedValues(field, rawValues)
            candidates += { data.rowsWith(schema.index.getValue(name), accepted) }
            return equalsCondition(field, rawValues)
        }
        if (name.endsWith(".regex")) {
            val field = schema.field(name.removeSuffix(".regex")) ?: throw LapisException("Unknown field: '$name'")
            return regexCondition(field, rawValues.single().toString())
        }
        val (base, isFrom) = when {
            name.endsWith("From") -> name.removeSuffix("From") to true
            name.endsWith("To") -> name.removeSuffix("To") to false
            else -> throw LapisException("Unknown field: '$name', known values are ${schema.fields.map { it.name }}")
        }
        val field = schema.field(base)?.takeIf { it.type in setOf(FieldType.INT, FieldType.FLOAT, FieldType.DATE) }
            ?: throw LapisException("Unknown field: '$name'")
        val bound = parse(field, rawValues.single() ?: return { true })
        val i = schema.index.getValue(field.name)
        return { row ->
            row.values[i]?.let { compareAny(it, bound).let { c -> if (isFrom) c >= 0 else c <= 0 } } == true
        }
    }

    fun equalsCondition(field: Field, rawValues: List<Any?>): (Row) -> Boolean {
        val i = schema.index.getValue(field.name)
        val accepted = acceptedValues(field, rawValues)
        return { row -> row.values[i] in accepted }
    }

    /** the values that match: lineage filters with `*` include the sublineages */
    private fun acceptedValues(field: Field, rawValues: List<Any?>): Set<Any?> {
        val lineage = data.lineages[field.name]
        return rawValues.flatMap { raw ->
            val text = raw?.toString()
            when {
                raw == null -> listOf(null)
                lineage != null && text!!.endsWith("*") -> lineage.withDescendants(text.dropLast(1)).toList()
                lineage != null -> listOf(lineage.resolve(text!!), text)
                else -> listOf(parse(field, raw))
            }
        }.toSet()
    }

    fun regexCondition(field: Field, pattern: String): (Row) -> Boolean {
        val i = schema.index.getValue(field.name)
        // RE2, as SILO: matches in linear time, so a pattern from the request cannot tie up the backend
        val regex = try {
            Pattern.compile(pattern)
        } catch (e: PatternSyntaxException) {
            throw LapisException("Invalid regular expression '$pattern': ${e.message}")
        }
        return { row -> (row.values[i] as? String)?.let { regex.matcher(it).find() } == true }
    }

    fun isNullCondition(fieldName: String): (Row) -> Boolean {
        val i = schema.index[fieldName] ?: throw LapisException("Unknown field: '$fieldName'")
        return { row -> row.values[i] == null }
    }

    private fun parse(field: Field, raw: Any): Any = try {
        when (field.type) {
            FieldType.INT -> (raw as? Number)?.toLong() ?: raw.toString().toLong()
            FieldType.FLOAT -> (raw as? Number)?.toDouble() ?: raw.toString().toDouble()
            FieldType.BOOLEAN -> raw as? Boolean ?: raw.toString().toBooleanStrict()
            else -> raw.toString()
        }
    } catch (e: IllegalArgumentException) {
        throw LapisException("'$raw' is not a valid value for ${field.name} (${field.type.name.lowercase()})")
    }

    private fun sequenceIndex(names: List<String>, prefix: String?, description: String): Int = when {
        prefix != null -> names.indexOfFirst { it.equals(prefix, ignoreCase = true) }
            .takeIf { it >= 0 } ?: throw LapisException("Unknown sequence name '$prefix' in $description")

        names.size == 1 -> 0

        else -> throw LapisException("$description needs a sequence name, one of $names")
    }

    /** "C123T", "123T", "123" (any mutation), "123." (the reference symbol), with "segment:" for several sequences */
    private fun mutationCondition(text: String, kind: SequenceKind, isNucleotide: Boolean): (Symbols) -> Boolean {
        val match = Regex("""^(?:(.+):)?([A-Za-z*\-.]?)(\d+)([A-Za-z*\-.]?)$""").find(text)
            ?: throw LapisException("Invalid mutation '$text'")
        val (prefix, _, positionText, toText) = match.destructured
        val names = if (isNucleotide) schema.nucleotideNames else schema.geneNames
        val sequence = sequenceIndex(names, prefix.takeIf { it.isNotEmpty() }, "mutation '$text'")
        val position = positionText.toInt() - 1
        val reference = kind.references[sequence].getOrNull(position)?.uppercaseChar()
            ?: throw LapisException("Position of mutation '$text' is outside the reference")
        val at = kind.offsets[sequence] + position
        val wanted = toText.uppercase().firstOrNull()
        return { symbols ->
            val symbol = symbols.symbolAt(at, kind.missing)
            when (wanted) {
                null -> symbol != null && symbol != kind.missing && !kind.couldBe(symbol, reference)
                '.', reference -> symbol == null
                else -> symbol == wanted
            }
        }
    }

    /** "ins_123:ACG" or "ins_segment:123:ACG"; "?" in the symbols stands for any symbols */
    private fun insertionCondition(text: String, isNucleotide: Boolean): (Symbols) -> Boolean {
        val match = Regex("""^ins_(?:(.+):)?(\d+):(.+)$""", RegexOption.IGNORE_CASE).find(text)
            ?: throw LapisException("Invalid insertion '$text'")
        val (prefix, position, symbols) = match.destructured
        val names = if (isNucleotide) schema.nucleotideNames else schema.geneNames
        val sequence = sequenceIndex(names, prefix.takeIf { it.isNotEmpty() }, "insertion '$text'")
        val pattern = Regex(
            symbols.split('?').joinToString(".*") { Regex.escape(it) }.replace("\\Q\\E", ""),
            RegexOption.IGNORE_CASE,
        )
        return { symbols ->
            symbols.insertions.any { (s, insertion) ->
                s == sequence && insertion.substringBefore(':') == position &&
                    pattern.matches(insertion.substringAfter(':'))
            }
        }
    }
}

/**
 * The part of the LAPIS advanced query language that Loculus uses: `and`, `or`, `!`/`not`, brackets,
 * `field='value'`, `field.regex='pattern'` and `isNull(field)`. Values are in single quotes, `\` escapes.
 */
private class AdvancedQueryParser(private val text: String, private val request: LapisRequest) {
    private var pos = 0

    fun parse(): (Row) -> Boolean = or().also {
        skipSpace()
        if (pos < text.length) fail()
    }

    private fun or(): (Row) -> Boolean {
        val parts = mutableListOf(and())
        while (keyword("or") || symbol("|")) parts += and()
        return { row -> parts.any { it(row) } }
    }

    private fun and(): (Row) -> Boolean {
        val parts = mutableListOf(not())
        while (keyword("and") || symbol("&")) parts += not()
        return { row -> parts.all { it(row) } }
    }

    private fun not(): (Row) -> Boolean {
        if (symbol("!") || keyword("not")) return not().let { inner -> { row -> !inner(row) } }
        if (symbol("(")) return or().also { if (!symbol(")")) fail() }
        if (keyword("isNull")) {
            if (!symbol("(")) fail()
            return request.isNullCondition(identifier()).also { if (!symbol(")")) fail() }
        }
        val name = identifier()
        if (!symbol("=")) fail()
        val value = quoted()
        return if (name.endsWith(".regex")) {
            request.regexCondition(field(name.removeSuffix(".regex")), value)
        } else {
            request.equalsCondition(field(name), listOf(value))
        }
    }

    private fun field(name: String) = request.fieldOf(name)

    private fun skipSpace() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }

    private fun symbol(s: String): Boolean {
        skipSpace()
        return text.startsWith(s, pos).also { if (it) pos += s.length }
    }

    private fun keyword(word: String): Boolean {
        skipSpace()
        val end = pos + word.length
        val matches = text.regionMatches(pos, word, 0, word.length, ignoreCase = true) &&
            (end == text.length || !(text[end].isLetterOrDigit() || text[end] == '_'))
        return matches.also { if (it) pos = end }
    }

    private fun identifier(): String {
        skipSpace()
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] in "_.")) pos++
        return text.substring(start, pos).ifEmpty { fail() }
    }

    private fun quoted(): String {
        if (!symbol("'")) fail()
        val result = StringBuilder()
        while (pos < text.length && text[pos] != '\'') {
            if (text[pos] == '\\' && pos + 1 < text.length) pos++
            result.append(text[pos++])
        }
        if (pos >= text.length) fail()
        pos++
        return result.toString()
    }

    private fun fail(): Nothing = throw LapisException("Invalid advanced query at position $pos: $text")
}

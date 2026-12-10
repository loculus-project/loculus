package org.loculus.backend.query

/** Nulls first; numbers by value; everything else by its natural order. */
fun compareAny(a: Any?, b: Any?): Int = when {
    a == null && b == null -> 0
    a == null -> -1
    b == null -> 1
    a is Number && b is Number -> a.toDouble().compareTo(b.toDouble())
    a is Boolean && b is Boolean -> a.compareTo(b)
    else -> a.toString().compareTo(b.toString())
}

private fun comparator(orderBy: List<OrderBy>, value: (Any, String) -> Any?) = Comparator<Any> { x, y ->
    for (o in orderBy) {
        val c = compareAny(value(x, o.field), value(y, o.field))
        if (c != 0) return@Comparator if (o.descending) -c else c
    }
    0
}

/** The answers of the LAPIS endpoints as rows of key-value pairs, before formatting. */
class LapisQueries(private val data: OrganismData) {
    private val schema = data.schema

    fun select(request: LapisRequest): List<Row> = data.rows.filter(request.filter)

    /** selected rows in the requested order, with offset and limit applied */
    fun page(request: LapisRequest): List<Row> {
        request.checkFields(request.orderBy.map { it.field })
        val ordered = select(request).let { rows ->
            if (request.orderBy.isEmpty()) {
                rows
            } else {
                rows.sortedWith(comparator(request.orderBy) { row, f -> (row as Row).values[schema.index.getValue(f)] })
            }
        }
        return ordered.drop(request.offset).let { rows -> request.limit?.let { rows.take(it) } ?: rows }
    }

    fun details(request: LapisRequest): List<Map<String, Any?>> {
        val fields = request.fields.ifEmpty { schema.fields.map { it.name } }
        request.checkFields(fields)
        val indices = fields.map { schema.index.getValue(it) }
        return page(request).map { row -> fields.indices.associate { fields[it] to row.values[indices[it]] } }
    }

    fun aggregated(request: LapisRequest): List<Map<String, Any?>> {
        request.checkFields(request.fields)
        val indices = request.fields.map { schema.index.getValue(it) }
        val counts = select(request).groupingBy { row -> indices.map { row.values[it] } }.eachCount()
        val result = counts.map { (key, count) ->
            linkedMapOf<String, Any?>("count" to count).apply {
                request.fields.forEachIndexed { i, f -> put(f, key[i]) }
            }
        }
        return order(result, request, request.fields + "count")
    }

    /**
     * Mutations among the selected rows with count / coverage >= minProportion. Only proper symbols count, and
     * coverage at a position is the number of selected rows with a proper symbol there: not the missing symbol and
     * not an ambiguity code.
     */
    fun mutations(request: LapisRequest, isNucleotide: Boolean): List<Map<String, Any?>> {
        val kind = if (isNucleotide) data.nucleotide else data.aminoAcid
        val rows = select(request)
        val counts = HashMap<Long, Int>()
        val missingAt = kind.references.map { IntArray(it.length + 1) }
        for (row in rows) {
            for (code in (if (isNucleotide) row.nucleotide else row.aminoAcid).mutations) {
                if (codeSymbol(code) in kind.proper) {
                    counts.merge(code, 1, Int::plus)
                } else {
                    // an ambiguity code: not covered, like the missing symbol
                    missingAt[codeSequence(code)].getOrNull(codePosition(code))?.let {
                        missingAt[codeSequence(code)][codePosition(code)]++
                    }
                    missingAt[codeSequence(code)].getOrNull(codePosition(code) + 1)?.let {
                        missingAt[codeSequence(code)][
                            codePosition(code) +
                                1,
                        ]--
                    }
                }
            }
        }
        for (row in rows) {
            val missing = (if (isNucleotide) row.nucleotide else row.aminoAcid).missing
            for (k in missing.indices step 3) {
                val diff = missingAt[missing[k]]
                diff[missing[k + 1].coerceAtMost(diff.size - 1)]++
                diff[missing[k + 2].coerceAtMost(diff.size - 1)]--
            }
        }
        missingAt.forEach { diff -> for (p in 1 until diff.size) diff[p] += diff[p - 1] }
        val prefixed = !isNucleotide || schema.isMultiSegmented
        val result = counts.mapNotNull { (code, count) ->
            val sequence = codeSequence(code)
            val position = codePosition(code)
            val coverage = rows.size - (missingAt[sequence].getOrNull(position) ?: 0)
            val proportion = count.toDouble() / coverage
            if (coverage == 0 || proportion < request.minProportion) return@mapNotNull null
            val from = kind.references[sequence].getOrNull(position)?.uppercaseChar() ?: '?'
            val name = kind.names[sequence]
            linkedMapOf(
                "mutation" to "${if (prefixed) "$name:" else ""}$from${position + 1}${codeSymbol(code)}",
                "count" to count,
                "coverage" to coverage,
                "proportion" to proportion,
                "sequenceName" to if (prefixed) name else null,
                "mutationFrom" to from.toString(),
                "mutationTo" to codeSymbol(code).toString(),
                "position" to position + 1,
            )
        }.sortedWith(
            compareBy({
                it["sequenceName"] as String?
            }, { it["position"] as Int }, { it["mutationTo"] as String }),
        )
        return order(result, request, MUTATION_FIELDS)
    }

    fun insertions(request: LapisRequest, isNucleotide: Boolean): List<Map<String, Any?>> {
        val names = if (isNucleotide) schema.nucleotideNames else schema.geneNames
        val prefixed = !isNucleotide || schema.isMultiSegmented
        val counts = select(request)
            .flatMap { row -> (if (isNucleotide) row.nucleotide else row.aminoAcid).insertions }
            .groupingBy { it }.eachCount()
        val result = counts.map { (key, count) ->
            val (sequence, insertion) = key
            val name = names[sequence]
            linkedMapOf(
                "insertion" to "ins_${if (prefixed) "$name:" else ""}$insertion",
                "count" to count,
                "insertedSymbols" to insertion.substringAfter(':'),
                "position" to insertion.substringBefore(':').toInt(),
                "sequenceName" to if (prefixed) name else null,
            )
        }
        return order(result, request, INSERTION_FIELDS)
    }

    private fun order(
        result: List<Map<String, Any?>>,
        request: LapisRequest,
        known: Collection<String>,
    ): List<Map<String, Any?>> {
        request.orderBy.firstOrNull {
            it.field !in known
        }?.let { throw LapisException("Cannot order by '${it.field}'") }
        val ordered = if (request.orderBy.isEmpty()) {
            result
        } else {
            @Suppress("UNCHECKED_CAST")
            result.sortedWith(comparator(request.orderBy) { item, f -> sortValue(item as Map<String, Any?>, f) })
        }
        return ordered.drop(request.offset).let { items -> request.limit?.let { items.take(it) } ?: items }
    }

    /** as LAPIS: mutations sort by sequence, symbol in the reference, then position; insertions by position */
    private fun sortValue(item: Map<String, Any?>, field: String): Any? = when (field) {
        "mutation" -> "%s\u0000%s\u0000%010d\u0000%s".format(
            item["sequenceName"] ?: "",
            item["mutationFrom"],
            item["position"],
            item["mutationTo"],
        )

        "insertion" -> "%s\u0000%010d\u0000%s".format(
            item["sequenceName"] ?: "",
            item["position"],
            item["insertedSymbols"],
        )

        else -> item[field]
    }

    companion object {
        val MUTATION_FIELDS =
            listOf(
                "mutation",
                "count",
                "coverage",
                "proportion",
                "sequenceName",
                "mutationFrom",
                "mutationTo",
                "position",
            )
        val INSERTION_FIELDS = listOf("insertion", "count", "insertedSymbols", "position", "sequenceName")
    }
}

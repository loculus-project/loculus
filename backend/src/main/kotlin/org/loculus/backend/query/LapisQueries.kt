package org.loculus.backend.query

import java.util.IdentityHashMap

/** Nulls first; numbers by value; lists element by element; everything else by its natural order. */
fun compareAny(a: Any?, b: Any?): Int = when {
    a == null && b == null -> 0

    a == null -> -1

    b == null -> 1

    a is Number && b is Number -> a.toDouble().compareTo(b.toDouble())

    a is Boolean && b is Boolean -> a.compareTo(b)

    a is List<*> && b is List<*> -> a.indices.firstNotNullOfOrNull { i -> compareAny(a[i], b[i]).takeIf { it != 0 } }
        ?: 0

    else -> a.toString().compareTo(b.toString())
}

private fun comparator(orderBy: List<OrderBy>, value: (Any, String) -> Any?) = Comparator<Any> { x, y ->
    for (o in orderBy) {
        val c = compareAny(value(x, o.field), value(y, o.field))
        if (c != 0) return@Comparator if (o.descending) -c else c
    }
    0
}

/** A LAPIS answer before formatting: one list of values per item, in the order of [header]. */
class Table(val header: List<String>, val rows: Sequence<List<Any?>>)

/** The answers of the LAPIS endpoints. */
class LapisQueries(private val data: OrganismData) {
    private val schema = data.schema

    /** the rows that match: only those with the most selective equality filter's values are tested */
    fun select(request: LapisRequest): List<Row> {
        if (request.filtersNothing) return data.rows
        val candidates = request.candidates.map { it() }.minByOrNull { it.size }
        return (candidates?.map { data.rows[it] } ?: data.rows).filter(request.filter)
    }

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

    /** streamed: a download of all metadata is never held in memory as a whole */
    fun details(request: LapisRequest): Table {
        val fields = request.fields.ifEmpty { schema.fields.map { it.name } }
        request.checkFields(fields)
        val indices = fields.map { schema.index.getValue(it) }
        return Table(fields, page(request).asSequence().map { row -> indices.map { row.values[it] } })
    }

    fun aggregated(request: LapisRequest): Table {
        request.checkFields(request.fields)
        if (request.fields.isEmpty()) {
            return order(
                listOf(mapOf("count" to select(request).size)),
                request,
                listOf("count"),
            )
        }
        val indices = request.fields.map { schema.index.getValue(it) }
        val counts = select(request).groupingBy { row -> indices.map { row.values[it] } }.eachCount()
        val result = counts.map { (key, count) ->
            linkedMapOf<String, Any?>("count" to count).apply {
                request.fields.forEachIndexed { i, f -> put(f, key[i]) }
            }
        }
        return order(result, request, listOf("count") + request.fields)
    }

    /**
     * Mutations among the selected rows with count / coverage >= minProportion. Only proper symbols count, and
     * coverage at a position is the number of selected rows with a proper symbol there: not the missing symbol and
     * not an ambiguity code.
     */
    fun mutations(request: LapisRequest, isNucleotide: Boolean): Table {
        val kind = if (isNucleotide) data.nucleotide else data.aminoAcid
        val rows = select(request)
        // rows often share their sequences: count each distinct one once, with its number of rows
        val weights = IdentityHashMap<Symbols, Int>()
        rows.forEach { row -> weights.merge(if (isNucleotide) row.nucleotide else row.aminoAcid, 1, Int::plus) }
        val symbols = kind.proper.length
        val counts = IntArray(kind.offsets.last() * symbols)
        // rows not covering a position: as differences (+n where n rows stop covering, -n where they resume), then summed
        val uncovered = IntArray(kind.offsets.last() + 1)
        val touched = IntBuffer()
        for ((sequences, weight) in weights) {
            for (code in sequences.mutations) {
                val at = codeAt(code)
                val proper = kind.properIndex[codeSymbolIndex(code)]
                if (proper >= 0) {
                    if (counts[at * symbols + proper] == 0) touched.add(at * symbols + proper)
                    counts[at * symbols + proper] += weight
                } else {
                    uncovered[at] += weight
                    uncovered[at + 1] -= weight
                }
            }
            val missing = sequences.missing
            for (k in missing.indices step 2) {
                uncovered[missing[k]] += weight
                uncovered[missing[k + 1]] -= weight
            }
        }
        for (at in 1 until uncovered.size) uncovered[at] += uncovered[at - 1]
        val prefixed = !isNucleotide || schema.isMultiSegmented
        val result = touched.toArray().apply { sort() }.asList().mapNotNull { cell ->
            val at = cell / symbols
            val count = counts[cell]
            val coverage = rows.size - uncovered[at]
            if (count.toDouble() / coverage < request.minProportion) return@mapNotNull null
            val sequence = kind.offsets.binarySearch(at).let { if (it < 0) -it - 2 else it }
            val position = at - kind.offsets[sequence]
            val name = kind.names[sequence]
            val from = kind.references[sequence][position].uppercaseChar()
            val to = kind.proper[cell % symbols]
            linkedMapOf(
                "mutation" to "${if (prefixed) "$name:" else ""}$from${position + 1}$to",
                "count" to count,
                "coverage" to coverage,
                "proportion" to count.toDouble() / coverage,
                "sequenceName" to if (prefixed) name else null,
                "mutationFrom" to from.toString(),
                "mutationTo" to to.toString(),
                "position" to position + 1,
            )
        }
        return order(result, request, MUTATION_FIELDS)
    }

    fun insertions(request: LapisRequest, isNucleotide: Boolean): Table {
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

    /** sorted, offset and limited, as a table with the columns [header] */
    private fun order(result: List<Map<String, Any?>>, request: LapisRequest, header: List<String>): Table {
        request.orderBy.firstOrNull {
            it.field !in header
        }?.let { throw LapisException("Cannot order by '${it.field}'") }
        val ordered = if (request.orderBy.isEmpty()) {
            result
        } else {
            @Suppress("UNCHECKED_CAST")
            result.sortedWith(comparator(request.orderBy) { item, f -> sortValue(item as Map<String, Any?>, f) })
        }
        val page = ordered.drop(request.offset).let { items -> request.limit?.let { items.take(it) } ?: items }
        return Table(header, page.asSequence().map { item -> header.map { item[it] } })
    }

    /** as LAPIS: mutations sort by sequence, symbol in the reference, then position; insertions by position */
    private fun sortValue(item: Map<String, Any?>, field: String): Any? = when (field) {
        "mutation" -> listOf(item["sequenceName"], item["mutationFrom"], item["position"], item["mutationTo"])
        "insertion" -> listOf(item["sequenceName"], item["position"], item["insertedSymbols"])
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

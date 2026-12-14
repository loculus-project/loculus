package org.loculus.backend.query

import com.fasterxml.jackson.databind.JsonNode
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.types.Insertion
import org.loculus.backend.types.ReleasedData
import java.util.concurrent.ConcurrentHashMap

/**
 * The query engine keeps the released data of each organism in memory, in the form LAPIS answers questions
 * about: metadata values, and per sequence the symbols that differ from the reference. Sequences themselves stay in
 * Postgres and are read when they are downloaded.
 */
enum class FieldType { STRING, INT, FLOAT, DATE, BOOLEAN }

/** [lineageIndex]: the name of the lineage definition the field's values are in (LAPIS's generateLineageIndex) */
data class Field(val name: String, val type: FieldType, val lineageIndex: String? = null)

/** The fields of the LAPIS database config of an organism, in its order. */
class QuerySchema(val fields: List<Field>, val referenceGenome: ReferenceGenome) {
    val index = fields.withIndex().associate { (i, f) -> f.name to i }
    val nucleotideNames = referenceGenome.nucleotideSequences.map { it.name }
    val geneNames = referenceGenome.genes.map { it.name }
    val isMultiSegmented = nucleotideNames.size > 1

    fun field(name: String) = index[name]?.let { fields[it] }
}

/**
 * Nucleotides or amino acids: [missing] is N or X. Only [proper] symbols count as mutations and as coverage; the
 * others are ambiguity codes. Positions of all sequences of a kind are numbered consecutively from [offsets].
 */
class SequenceKind(val references: List<String>, val missing: Char, val names: List<String>, val proper: String) {
    val offsets = references.runningFold(0) { offset, reference -> offset + reference.length }.toIntArray()

    /** index of a symbol (as in [SYMBOLS]) in [proper], or -1 */
    val properIndex = IntArray(SYMBOLS.length) { proper.indexOf(SYMBOLS[it]) }

    /** whether [symbol] could stand for [reference]: the symbol itself, or an ambiguity code that includes it */
    fun couldBe(symbol: Char, reference: Char) = symbol == reference || reference in (AMBIGUITY[symbol] ?: "")

    companion object {
        private val AMBIGUITY = mapOf(
            'R' to "AG", 'Y' to "CT", 'S' to "CG", 'W' to "AT", 'K' to "GT", 'M' to "AC",
            'B' to "CGTDN", 'D' to "AGT", 'H' to "ACT", 'V' to "ACG", 'Z' to "EQ", 'J' to "IL",
        )
    }
}

/** One released sequence entry: its metadata values in field order, and what its sequences hold. */
class Row(val values: Array<Any?>, val nucleotide: Symbols, val aminoAcid: Symbols) {
    /** as stored in query_accessions, read back by [RowBuilder.fromJson] */
    fun toJson(schema: QuerySchema) = mapOf(
        "values" to
            schema.fields.indices.filter { values[it] != null }.associate { schema.fields[it].name to values[it] },
        "nucleotide" to nucleotide.toJson(),
        "aminoAcid" to aminoAcid.toJson(),
    )
}

/**
 * Positions are numbered across all sequences of a kind ([SequenceKind.offsets]). [mutations] holds a sorted code
 * ([mutationCode]) for every position whose symbol is neither the reference nor the missing symbol; [missing] holds
 * (start, end exclusive) pairs of runs of the missing symbol. A sequence that is null altogether counts as missing
 * over its full length. Rows with the same sequences (often several versions of an accession) share one instance.
 */
class Symbols(val mutations: IntArray, val missing: IntArray, val insertions: List<Pair<Int, String>>) {
    /** symbol at a position, or null if it is the reference */
    fun symbolAt(at: Int, missingSymbol: Char): Char? {
        val i = mutations.binarySearch(mutationCode(at, 0)).let { if (it < 0) -it - 1 else it }
        if (i < mutations.size && codeAt(mutations[i]) == at) return codeSymbol(mutations[i])
        for (k in missing.indices step 2) if (at >= missing[k] && at < missing[k + 1]) return missingSymbol
        return null
    }

    override fun equals(other: Any?) = other is Symbols && mutations.contentEquals(other.mutations) &&
        missing.contentEquals(other.missing) && insertions == other.insertions

    override fun hashCode() = 31 * mutations.contentHashCode() + missing.contentHashCode()

    fun toJson() = mapOf(
        "mutations" to mutations,
        "missing" to missing,
        "insertions" to insertions.map { listOf(it.first, it.second) },
    )
}

/** every symbol that can be stored: nucleotides, amino acids and the ambiguity codes of both */
const val SYMBOLS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ*-"

/** position (across all sequences of a kind) and symbol index in 5 bits: sorts by position */
fun mutationCode(at: Int, symbolIndex: Int) = (at shl 5) or symbolIndex
fun codeAt(code: Int) = code ushr 5
fun codeSymbolIndex(code: Int) = code and 31
fun codeSymbol(code: Int) = SYMBOLS[code and 31]

class OrganismData(
    val schema: QuerySchema,
    val rows: List<Row>,
    val dataVersion: Long,
    val lineages: Map<String, LineageIndex> = emptyMap(),
) {
    val nucleotide =
        SequenceKind(
            schema.referenceGenome.nucleotideSequences.map {
                it.sequence
            },
            'N',
            schema.nucleotideNames,
            "ACGT-",
        )
    val aminoAcid =
        SequenceKind(schema.referenceGenome.genes.map { it.sequence }, 'X', schema.geneNames, "ACDEFGHIKLMNPQRSTVWY*-")

    /** small answers computed from this data, by request (see LapisController): they go when the data does */
    val responses = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>) = size > 1000
    }

    private val accessionField = schema.index.getValue("accession")
    private val versionField = schema.index.getValue("version")
    private val indices = ConcurrentHashMap<Int, Map<Any?, IntArray>>()
    private val sequenceMatches = ConcurrentHashMap<String, IntArray>()
    private val rowsBySymbols = mapOf(true to { r: Row -> r.nucleotide }, false to { r: Row -> r.aminoAcid })
        .mapValues { (_, symbols) ->
            lazy { rows.indices.groupBy { symbols(rows[it]) }.mapValues { it.value.toIntArray() } }
        }

    /**
     * positions in [rows] of the rows whose nucleotide (or amino acid) sequences pass [test]: tested once per distinct
     * sequence set rather than once per row, and remembered under [key] until the data changes
     */
    fun rowsWhoseSequences(isNucleotide: Boolean, key: String, test: (Symbols) -> Boolean): IntArray {
        if (sequenceMatches.size > 1000) sequenceMatches.clear()
        return sequenceMatches.getOrPut("$isNucleotide $key") {
            rowsBySymbols.getValue(isNucleotide).value.filterKeys(test).values.flatMap {
                it.asList()
            }.toIntArray().apply { sort() }
        }
    }

    /** positions in [rows] of the rows whose value of field [field] is one of [values]: from an index built on first use */
    fun rowsWith(field: Int, values: Set<Any?>): IntArray {
        val index = indices.getOrPut(field) {
            rows.indices.groupBy { rows[it].values[field] }.mapValues { it.value.toIntArray() }
        }
        return values.flatMap { index[it]?.asList().orEmpty() }.toIntArray().apply { sort() }
    }

    // the order of a full load: by accession, then version
    private val order = compareBy<Row>({ it.values[accessionField] as String }, { it.values[versionField] as Long })

    /** a copy where every row of [accessions] is replaced by [newRows], merged into place */
    fun replaceAccessions(accessions: Set<String>, newRows: List<Row>, dataVersion: Long): OrganismData {
        val kept = rows.filter { it.values[accessionField] !in accessions }
        val added = newRows.sortedWith(order)
        val merged = ArrayList<Row>(kept.size + added.size)
        var i = 0
        var j = 0
        while (i < kept.size || j < added.size) {
            merged +=
                if (j == added.size ||
                    (i < kept.size && order.compare(kept[i], added[j]) <= 0)
                ) {
                    kept[i++]
                } else {
                    added[j++]
                }
        }
        return OrganismData(schema, merged, dataVersion, lineages)
    }
}

/** Converts released data into rows, keeping only what the queries need, and sharing equal values and sequences. */
class RowBuilder(private val schema: QuerySchema) {
    private val shared = HashMap<Any, Any>()
    private val nucleotideReferences = schema.referenceGenome.nucleotideSequences.map { it.sequence.uppercase() }
    private val geneReferences = schema.referenceGenome.genes.map { it.sequence.uppercase() }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> share(value: T): T = shared.getOrPut(value) { value } as T

    fun fromJson(json: JsonNode) = Row(
        values = Array(schema.fields.size) { i -> value(json["values"][schema.fields[i].name], schema.fields[i].type) },
        nucleotide = symbolsFromJson(json["nucleotide"]),
        aminoAcid = symbolsFromJson(json["aminoAcid"]),
    )

    private fun symbolsFromJson(json: JsonNode) = share(
        Symbols(
            json["mutations"].map { it.asInt() }.toIntArray(),
            json["missing"].map { it.asInt() }.toIntArray(),
            json["insertions"].map { it[0].asInt() to share(it[1].asText()) },
        ),
    )

    fun build(data: ReleasedData) = Row(
        values = Array(schema.fields.size) { i -> value(data.metadata[schema.fields[i].name], schema.fields[i].type) },
        nucleotide = symbols(
            schema.nucleotideNames,
            nucleotideReferences,
            data.alignedNucleotideSequences,
            data.nucleotideInsertions,
            'N',
        ),
        aminoAcid = symbols(
            schema.geneNames,
            geneReferences,
            data.alignedAminoAcidSequences,
            data.aminoAcidInsertions,
            'X',
        ),
    )

    private fun value(node: JsonNode?, type: FieldType): Any? = when {
        node == null || node.isNull -> null
        type == FieldType.INT -> share(node.asLong())
        type == FieldType.FLOAT -> share(node.asDouble())
        type == FieldType.BOOLEAN -> node.asBoolean()
        else -> share(node.asText())
    }

    private fun symbols(
        names: List<String>,
        references: List<String>,
        sequences: Map<String, String?>,
        insertions: Map<String, List<Insertion>>,
        missingSymbol: Char,
    ): Symbols {
        val mutations = IntBuffer()
        val missing = IntBuffer()
        var offset = 0
        names.forEachIndexed { s, name ->
            val reference = references[s]
            val o = offset.also { offset += reference.length }
            val sequence = sequences[name] ?: return@forEachIndexed missing.add(o, o + reference.length)
            var runStart = -1
            for (p in 0 until minOf(sequence.length, reference.length)) {
                val symbol = sequence[p].uppercaseChar()
                // symbols that are neither known nor the reference count as missing
                val symbolIndex = if (symbol == reference[p] || symbol == missingSymbol) -1 else SYMBOLS.indexOf(symbol)
                if (symbol == missingSymbol || (symbolIndex < 0 && symbol != reference[p])) {
                    if (runStart < 0) runStart = p
                    continue
                }
                if (runStart >= 0) missing.add(o + runStart, o + p).also { runStart = -1 }
                if (symbolIndex >= 0) mutations.add(mutationCode(o + p, symbolIndex))
            }
            if (runStart >= 0) missing.add(o + runStart, o + minOf(sequence.length, reference.length))
        }
        val inserted = names.withIndex().flatMap { (s, name) ->
            insertions[name].orEmpty().map { s to share("${it.position}:${it.sequence}") }
        }
        return share(Symbols(mutations.toArray().apply { sort() }, missing.toArray(), inserted))
    }
}

class IntBuffer {
    private var data = IntArray(64)
    private var size = 0

    fun add(vararg values: Int) {
        if (size + values.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + values.size))
        values.copyInto(data, size)
        size += values.size
    }

    fun toArray() = data.copyOf(size)
}

/**
 * A lineage system or hierarchical filter: the LAPIS lineage definition file, `{name: {parents: [...], aliases: [...]}}`.
 */
class LineageIndex(val definition: Map<String, Map<String, List<String>>>) {
    private val canonical = definition.flatMap { (name, entry) ->
        entry["aliases"].orEmpty().map { it to name }
    }.toMap()
    private val children = definition.flatMap { (name, entry) -> entry["parents"].orEmpty().map { it to name } }
        .groupBy({ it.first }, { it.second })

    fun resolve(value: String) = canonical[value] ?: value

    fun withDescendants(value: String): Set<String> {
        val result = LinkedHashSet<String>()
        val stack = ArrayDeque(listOf(resolve(value)))
        while (stack.isNotEmpty()) stack.removeLast().let { if (result.add(it)) stack += children[it].orEmpty() }
        return result + result.flatMap { name -> definition[name]?.get("aliases").orEmpty() }
    }
}

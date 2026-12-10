package org.loculus.backend.query

import com.fasterxml.jackson.databind.JsonNode
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.types.Insertion
import org.loculus.backend.types.ReleasedData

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
 * others are ambiguity codes.
 */
class SequenceKind(val references: List<String>, val missing: Char, val names: List<String>, val proper: String) {
    /** whether [symbol] could stand for [reference]: the symbol itself, or an ambiguity code that includes it */
    fun couldBe(symbol: Char, reference: Char) = symbol == reference || reference in (AMBIGUITY[symbol] ?: "")

    companion object {
        private val AMBIGUITY = mapOf(
            'R' to "AG", 'Y' to "CT", 'S' to "CG", 'W' to "AT", 'K' to "GT", 'M' to "AC",
            'B' to "CGTDN", 'D' to "AGT", 'H' to "ACT", 'V' to "ACG", 'Z' to "EQ", 'J' to "IL",
        )
    }
}

/**
 * One released sequence entry. [mutations] holds a sorted code ([mutationCode]) for every position whose symbol is
 * neither the reference nor the missing symbol; [missing] holds (sequence index, start, end exclusive) triples of
 * runs of the missing symbol, 0-based. A sequence that is null altogether counts as missing over its full length.
 */
class Row(val values: Array<Any?>, val nucleotide: Symbols, val aminoAcid: Symbols)

class Symbols(val mutations: LongArray, val missing: IntArray, val insertions: List<Pair<Int, String>>) {
    /** symbol at a 0-based position, or null if it is the reference */
    fun symbolAt(sequence: Int, position: Int, missingSymbol: Char): Char? {
        val base = mutationCode(sequence, position, 0.toChar())
        val i = mutations.binarySearch(base).let { if (it < 0) -it - 1 else it }
        if (i < mutations.size && mutations[i] ushr 8 == base ushr 8) return (mutations[i] and 0xFF).toInt().toChar()
        for (k in missing.indices step 3) {
            if (missing[k] == sequence && position >= missing[k + 1] && position < missing[k + 2]) return missingSymbol
        }
        return null
    }
}

fun mutationCode(sequence: Int, position: Int, symbol: Char) =
    (sequence.toLong() shl 40) or (position.toLong() shl 8) or symbol.code.toLong()

fun codeSequence(code: Long) = (code ushr 40).toInt()
fun codePosition(code: Long) = ((code ushr 8) and 0xFFFFFFFF).toInt()
fun codeSymbol(code: Long) = (code and 0xFF).toInt().toChar()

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
    private val accessionField = schema.index.getValue("accession")
    private val versionField = schema.index.getValue("version")

    /** a copy where every row of [accessions] is replaced by [newRows] */
    fun replaceAccessions(accessions: Set<String>, newRows: List<Row>, dataVersion: Long) = OrganismData(
        schema,
        // the order of a full load: by accession, then version
        (rows.filter { it.values[accessionField] !in accessions } + newRows)
            .sortedWith(compareBy({ it.values[accessionField] as String }, { it.values[versionField] as Long })),
        dataVersion,
        lineages,
    )
}

/** Converts released data into rows, keeping only what the queries need. */
class RowBuilder(private val schema: QuerySchema) {
    private val strings = HashMap<String, String>()
    private val nucleotideReferences = schema.referenceGenome.nucleotideSequences.map { it.sequence }
    private val geneReferences = schema.referenceGenome.genes.map { it.sequence }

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
        type == FieldType.INT -> node.asLong()
        type == FieldType.FLOAT -> node.asDouble()
        type == FieldType.BOOLEAN -> node.asBoolean()
        else -> node.asText().let { strings.getOrPut(it) { it } }
    }

    private fun symbols(
        names: List<String>,
        references: List<String>,
        sequences: Map<String, String?>,
        insertions: Map<String, List<Insertion>>,
        missingSymbol: Char,
    ): Symbols {
        val mutations = ArrayList<Long>()
        val missing = ArrayList<Int>()
        names.forEachIndexed { s, name ->
            val reference = references[s]
            val sequence = sequences[name]
            if (sequence == null) {
                missing += listOf(s, 0, reference.length)
                return@forEachIndexed
            }
            var runStart = -1
            for (p in sequence.indices) {
                val symbol = sequence[p].uppercaseChar()
                if (symbol == missingSymbol) {
                    if (runStart < 0) runStart = p
                    continue
                }
                if (runStart >= 0) missing += listOf(s, runStart, p).also { runStart = -1 }
                if (p >= reference.length ||
                    symbol != reference[p].uppercaseChar()
                ) {
                    mutations += mutationCode(s, p, symbol)
                }
            }
            if (runStart >= 0) missing += listOf(s, runStart, sequence.length)
        }
        val inserted = names.withIndex().flatMap { (s, name) ->
            insertions[name].orEmpty().map {
                s to
                    strings.getOrPut("${it.position}:${it.sequence}") { "${it.position}:${it.sequence}" }
            }
        }
        return Symbols(mutations.toLongArray().apply { sort() }, missing.toIntArray(), inserted)
    }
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

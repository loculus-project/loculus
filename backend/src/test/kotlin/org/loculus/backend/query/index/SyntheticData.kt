package org.loculus.backend.query.index

import org.loculus.backend.query.schema.Alphabet
import org.loculus.backend.query.schema.FieldType
import org.loculus.backend.query.schema.MetadataField
import org.loculus.backend.query.schema.MutationCode
import org.loculus.backend.query.schema.QuerySchema
import java.time.LocalDate
import kotlin.random.Random

/**
 * Generated, SARS-CoV-2-shaped entries for benchmarks (seeded: the same [seed] gives the same rows in the same
 * call order):
 * - one 29,903 nt segment and 7 genes (9,364 aa) with random references
 * - metadata: accession (unique), version (1-3), versionStatus (3 values, 90 % latest), isRevocation (0.5 %),
 *   country (200, Zipf-like, bitmap-indexed like `generateIndex` fields), division (5,000), host (20),
 *   pangoLineage (2,000, Zipf-like), date (4 years), releasedAtTimestamp, submitter (500), groupId (50)
 * - per entry: the 35 nucleotide and 15 amino acid mutations of its lineage, plus up to 3 private nucleotide
 *   mutations; ragged ends and 0-6 missing (N) runs of 20-400 nt; 3 % with a deletion of 6-9 nt;
 *   2 % with an insertion
 */
class SyntheticData(seed: Int = 42) {
    private val random = Random(seed)

    val metadata = listOf(
        MetadataField("accessionVersion", FieldType.STRING),
        MetadataField("accession", FieldType.STRING),
        MetadataField("version", FieldType.INT),
        MetadataField("versionStatus", FieldType.STRING),
        MetadataField("isRevocation", FieldType.BOOLEAN),
        MetadataField("country", FieldType.STRING, generateIndex = true),
        MetadataField("division", FieldType.STRING),
        MetadataField("host", FieldType.STRING),
        MetadataField("pangoLineage", FieldType.STRING),
        MetadataField("date", FieldType.DATE),
        MetadataField("releasedAtTimestamp", FieldType.INT),
        MetadataField("submitter", FieldType.STRING),
        MetadataField("groupId", FieldType.INT),
    )

    fun randomReference(length: Int, symbols: String) =
        String(CharArray(length) { symbols[random.nextInt(symbols.length)] })

    val schema: QuerySchema = IndexTestSupport.schema(
        metadata = metadata,
        nucleotide = mapOf("main" to randomReference(29_903, "ACGT")),
        genes = listOf("ORF1a" to 4405, "ORF1b" to 2695, "S" to 1273, "ORF3a" to 275, "M" to 222, "N" to 419, "E" to 75)
            .associate { (name, length) -> name to randomReference(length, "ACDEFGHIKLMNPQRSTVWY") },
    ).let {
        QuerySchema(
            it.organism, it.instanceName, it.primaryKey, it.metadata, it.nucleotideSequences, it.genes,
            it.features, it.lineageDefinitions, defaultOrderBy = "date", defaultOrderDescending = true,
        )
    }

    /** Zipf-like pick from 0 until n: small values are much more frequent */
    fun zipf(n: Int): Int = (n * Math.pow(random.nextDouble(), 3.0)).toInt().coerceAtMost(n - 1)

    val nuc = schema.nucleotideSequences[0]
    val lineageMutations: List<IntArray> = List(2_000) {
        val nucCodes = IntArray(35) {
            val position = 1 + random.nextInt(nuc.length)
            val ref = nuc.referenceSymbolIndex(position)
            var symbol: Int
            do symbol = Alphabet.NUCLEOTIDE.indexOf("ACGT"[random.nextInt(4)]) while (symbol == ref)
            MutationCode.encode(nuc.index, position, symbol)
        }
        val aaCodes = IntArray(15) {
            val gene = schema.genes[random.nextInt(schema.genes.size)]
            val position = 1 + random.nextInt(gene.length)
            val ref = gene.referenceSymbolIndex(position)
            var symbol: Int
            do symbol = Alphabet.AMINO_ACID.indexOf("ACDEFGHIKLMNPQRSTVWY"[random.nextInt(20)]) while (symbol == ref)
            MutationCode.encode(gene.index, position, symbol)
        }
        nucCodes + aaCodes
    }
    val firstDay = LocalDate.of(2021, 1, 1).toEpochDay().toInt()

    fun row(id: Int): IndexRow {
        val lineage = zipf(2_000)
        val version = 1 + zipf(3)
        val codes = ArrayList<Int>(60)
        lineageMutations[lineage].forEach { codes.add(it) }
        repeat(3) {
            val position = 1 + random.nextInt(nuc.length)
            val ref = nuc.referenceSymbolIndex(position)
            val symbol = Alphabet.NUCLEOTIDE.indexOf("ACGT"[random.nextInt(4)])
            if (symbol != ref) codes.add(MutationCode.encode(nuc.index, position, symbol))
        }
        if (random.nextDouble() < 0.03) {
            val start = 1 + random.nextInt(nuc.length - 10)
            for (p in start until start + 6 + random.nextInt(4)) codes.add(MutationCode.encode(nuc.index, p, 0))
        }
        // missing runs: ragged ends plus a few internal runs, disjoint and sorted
        val missing = ArrayList<Int>()
        var cursor = 1
        val head = 1 + random.nextInt(60)
        missing.addAll(listOf(nuc.index, 1, head))
        cursor = head + 1000
        repeat(random.nextInt(7)) {
            val start = cursor + random.nextInt(3000)
            val end = start + 20 + random.nextInt(380)
            if (end < nuc.length - 200) {
                missing.addAll(listOf(nuc.index, start, end))
                cursor = end + 1
            }
        }
        missing.addAll(listOf(nuc.index, nuc.length - random.nextInt(80), nuc.length + 1))
        val missingSet = missing.chunked(3)
        val distinctCodes = codes.distinctBy { MutationCode.seqIndex(it) * 1_000_000 + MutationCode.position(it) }
            .filter { code ->
                MutationCode.seqIndex(code) != nuc.index ||
                    missingSet.none { (_, s, e) -> MutationCode.position(code) in s until e }
            }
        val insertions = if (random.nextDouble() < 0.02) {
            listOf("${nuc.index}:${1 + random.nextInt(nuc.length)}:${randomReference(3 + random.nextInt(6), "ACGT")}")
        } else {
            emptyList()
        }
        val accession = "LOC_%07d".format(id)
        return IndexRow.of(
            schema,
            id,
            mapOf(
                "accessionVersion" to "$accession.$version",
                "accession" to accession,
                "version" to version.toLong(),
                "versionStatus" to
                    if (random.nextDouble() <
                        0.9
                    ) {
                        "LATEST_VERSION"
                    } else {
                        listOf("REVISED", "REVOKED")[random.nextInt(2)]
                    },
                "isRevocation" to (random.nextDouble() < 0.005),
                "country" to "Country${zipf(200)}",
                "division" to "Division${zipf(5_000)}",
                "host" to "Host${zipf(20)}",
                "pangoLineage" to "L.$lineage",
                "date" to LocalDate.ofEpochDay((firstDay + random.nextInt(4 * 365)).toLong()).toString(),
                "releasedAtTimestamp" to 1_700_000_000L + id * 60L,
                "submitter" to "user${zipf(500)}",
                "groupId" to (1 + zipf(50)).toLong(),
            ),
            presentSequences = IntArray(1 + schema.genes.size) { it },
            mutations = distinctCodes.toIntArray(),
            missing = missing.toIntArray(),
            insertions = insertions,
        )
    }

    /** the metadata of [row] by field name, as stored in query_entries.metadata */
    fun metadataOf(row: IndexRow): Map<String, Any?> =
        metadata.indices.associate { metadata[it].name to row.values[it] }.filterValues { it != null }
}

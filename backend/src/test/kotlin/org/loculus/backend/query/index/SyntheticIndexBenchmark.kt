package org.loculus.backend.query.index

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.loculus.backend.query.filter.And
import org.loculus.backend.query.filter.BooleanEquals
import org.loculus.backend.query.filter.DateBetween
import org.loculus.backend.query.filter.Filter
import org.loculus.backend.query.filter.HasMutation
import org.loculus.backend.query.filter.Not
import org.loculus.backend.query.filter.Or
import org.loculus.backend.query.filter.StringEquals
import org.loculus.backend.query.filter.StringRegex
import org.loculus.backend.query.filter.True
import org.loculus.backend.query.request.OrderByField
import org.loculus.backend.query.request.OrderDirection
import org.loculus.backend.query.schema.Alphabet
import org.loculus.backend.query.schema.FieldType
import org.loculus.backend.query.schema.MetadataField
import org.loculus.backend.query.schema.MutationCode
import org.loculus.backend.query.schema.QuerySchema
import org.loculus.backend.query.schema.SequenceType
import java.io.File
import java.time.LocalDate
import kotlin.random.Random

/**
 * Index benchmark on generated, SARS-CoV-2-shaped data: needs no database and no real data, so it can pin the
 * index's performance before and after a refactoring.
 *
 *   QUERY_INDEX_SYNTHETIC_BENCHMARK=1 TEST_MAX_HEAP=4g [SYNTHETIC_ENTRIES=200000] \
 *   [SYNTHETIC_BENCHMARK_OUT=results.tsv] ./gradlew test --tests '*SyntheticIndexBenchmark'
 *
 * Data: [SyntheticData] (seeded, so every run builds the same index).
 * Each operation runs [WARMUP] times, then [RUNS] times; the median is reported.
 */
@EnabledIfEnvironmentVariable(named = "QUERY_INDEX_SYNTHETIC_BENCHMARK", matches = "1")
class SyntheticIndexBenchmark {
    private val entries = System.getenv("SYNTHETIC_ENTRIES")?.toInt() ?: 200_000
    private val data = SyntheticData()
    private val schema = data.schema
    private val nuc = data.nuc
    private val firstDay = data.firstDay
    private val random = Random(7)

    private fun row(id: Int) = data.row(id)

    private val results = ArrayList<Pair<String, Double>>()

    private fun <T> measure(name: String, runs: Int = RUNS, op: () -> T): T {
        repeat(WARMUP) { op() }
        val times = DoubleArray(runs)
        var result: T? = null
        for (i in 0 until runs) {
            val start = System.nanoTime()
            result = op()
            times[i] = (System.nanoTime() - start) / 1e6
        }
        times.sort()
        val median = times[runs / 2]
        results.add(name to median)
        println("bench %-60s %10.3f ms".format(name, median))
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    @Test
    fun benchmark() {
        val rows = (0 until entries).map { row(it) }
        val buildStart = System.nanoTime()
        val index = InMemoryOrganismIndex.build(schema, rows)
        val buildMs = (System.nanoTime() - buildStart) / 1e6
        results.add("build ($entries entries)" to buildMs)
        val memory = index.memoryUsage().values.sum()
        println("bench build: %.0f ms, index ~%d MB".format(buildMs, memory / 1_000_000))

        val latest = And(
            listOf(StringEquals("versionStatus", "LATEST_VERSION"), BooleanEquals("isRevocation", false)),
        )
        val all = index.evaluate(True)
        val latestIds = index.evaluate(latest)
        val country = StringEquals("country", "Country3")
        val countryIds = index.evaluate(And(listOf(latest, country)))
        val accessions = (0 until 1_000).map { StringEquals("accession", "LOC_%07d".format(it * (entries / 1_000))) }
        println("bench sets: all=${all.cardinality} latest=${latestIds.cardinality} country=${countryIds.cardinality}")

        measure("evaluate latest (website default filter)") { index.evaluate(latest).cardinality }
        measure("evaluate latest & country & date range") {
            index.evaluate(
                And(listOf(latest, country, DateBetween("date", firstDay + 365, firstDay + 730))),
            ).cardinality
        }
        measure("evaluate latest & division regex (literal)") {
            index.evaluate(And(listOf(latest, StringRegex("division", "on12")))).cardinality
        }
        measure("evaluate latest & lineage in 50 values") {
            index.evaluate(And(listOf(latest, Or((0 until 50).map { StringEquals("pangoLineage", "L.$it") }))))
                .cardinality
        }
        measure("evaluate HasMutation & !country") {
            val position = MutationCode.position(data.lineageMutations[0][0])
            index.evaluate(And(listOf(HasMutation(nuc.index, position), Not(country)))).cardinality
        }
        measure("evaluate 1000 accessions (Or)") { index.evaluate(Or(accessions)).cardinality }
        measure("aggregate count, latest") { index.aggregate(latestIds, emptyList()) }
        measure("aggregate by country, latest") { index.aggregate(latestIds, listOf("country")) }
        measure("aggregate by date, latest") { index.aggregate(latestIds, listOf("date")) }
        measure("aggregate by country+date, latest") { index.aggregate(latestIds, listOf("country", "date")) }
        measure("aggregate by division+host+lineage, latest") {
            index.aggregate(latestIds, listOf("division", "host", "pangoLineage"))
        }
        measure("aggregate by date.isoWeek, country subset") { index.aggregate(countryIds, listOf("date.isoWeek")) }
        val dateDesc = listOf(OrderByField("date", OrderDirection.DESCENDING))
        measure("select latest by date desc, limit 100 (search table)") {
            index.select(latestIds, dateDesc, null, 0, 100)
        }
        measure("select latest by date desc, offset 10000 limit 100") {
            index.select(latestIds, dateDesc, null, 10_000, 100)
        }
        measure("select latest by division asc, limit 100") {
            index.select(latestIds, listOf(OrderByField("division", OrderDirection.ASCENDING)), null, 0, 100)
        }
        measure("select country subset, all, by date") { index.select(countryIds, dateDesc, null, 0, null) }
        measure("nucleotide mutations, latest, 5 %") { index.mutations(latestIds, SequenceType.NUCLEOTIDE, 0.05) }
        measure("nucleotide mutations, all, 5 %") { index.mutations(all, SequenceType.NUCLEOTIDE, 0.05) }
        measure("nucleotide mutations, country subset, 5 %") {
            index.mutations(countryIds, SequenceType.NUCLEOTIDE, 0.05)
        }
        measure("nucleotide mutations, country subset, 0 %") {
            index.mutations(countryIds, SequenceType.NUCLEOTIDE, 0.0)
        }
        measure("amino acid mutations, latest, 5 %") { index.mutations(latestIds, SequenceType.AMINO_ACID, 0.05) }
        measure("nucleotide insertions, latest") { index.insertions(latestIds, SequenceType.NUCLEOTIDE) }

        var next = entries
        measure("apply 1 new entry", runs = 21) { index.apply(listOf(row(next++)), emptyList()) }
        measure("apply 1 replaced entry", runs = 21) {
            val id = random.nextInt(entries)
            index.apply(listOf(row(id)), emptyList())
        }
        measure("apply 100 replaced entries", runs = 11) {
            index.apply((0 until 100).map { row(random.nextInt(entries)) }, emptyList())
        }

        System.getenv("SYNTHETIC_BENCHMARK_OUT")?.let { path ->
            File(path).writeText(
                "operation\tmedian_ms\n" + results.joinToString("") { (n, ms) -> "$n\t${"%.3f".format(ms)}\n" },
            )
        }
    }

    private companion object {
        const val WARMUP = 5
        const val RUNS = 15
    }
}

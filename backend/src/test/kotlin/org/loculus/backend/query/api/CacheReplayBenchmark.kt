package org.loculus.backend.query.api

import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.loculus.backend.controller.EndpointTest
import org.loculus.backend.query.QuerySchemaRegistry
import org.loculus.backend.query.cache.ResponseCache
import org.loculus.backend.query.cache.ResponseCacheProperties
import org.loculus.backend.query.index.InMemoryOrganismIndex
import org.loculus.backend.query.index.OrganismIndex
import org.loculus.backend.query.index.OrganismIndexProvider
import org.loculus.backend.query.index.SyntheticData
import org.loculus.backend.query.store.PostgresQueryStore
import org.loculus.backend.query.store.StoredMetadata
import org.loculus.backend.query.store.StoredMetadataCompressor
import org.loculus.backend.service.submission.CompressionDictService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.util.unit.DataSize
import java.io.File
import java.sql.Connection
import kotlin.random.Random

/**
 * Replays a website-like mix of LAPIS GET requests against the real controller, Postgres store (Testcontainers) and
 * an index over [SyntheticData], once without the response cache and once per cache size, and reports latency and
 * hit ratio per request kind. In-process (MockMvc): no network, no website cache in front.
 *
 *   QUERY_CACHE_BENCHMARK=1 TEST_MAX_HEAP=4g [CACHE_BENCHMARK_ENTRIES=200000] [CACHE_BENCHMARK_REQUESTS=4000] \
 *   [CACHE_BENCHMARK_OUT=results.tsv] ./gradlew test --tests '*CacheReplayBenchmark'
 */
@EnabledIfEnvironmentVariable(named = "QUERY_CACHE_BENCHMARK", matches = "1")
@EndpointTest(
    properties = [
        "loculus.query-engine.enabled=true",
        "loculus.query-engine.projector-initial-delay-ms=3600000",
        "loculus.query-engine.projector-interval-ms=3600000",
    ],
)
class CacheReplayBenchmark(
    @Autowired private val store: PostgresQueryStore,
    @Autowired private val compressionDictService: CompressionDictService,
) {
    private val entries = System.getenv("CACHE_BENCHMARK_ENTRIES")?.toInt() ?: 200_000
    private val requestCount = System.getenv("CACHE_BENCHMARK_REQUESTS")?.toInt() ?: 4_000
    private val data = SyntheticData()
    private val mapper = ObjectMapper()

    private fun <T> sql(block: (Connection) -> T): T = transaction {
        block(TransactionManager.current().connection.connection as Connection)
    }

    private fun load(): InMemoryOrganismIndex {
        val rows = (0 until entries).map { data.row(it) }
        val json = rows.map { mapper.writeValueAsBytes(data.metadataOf(it)) }
        val dictionary = StoredMetadata.trainDictionary(json.take(20_000))!!
        val dictId = transaction { compressionDictService.getDictIdOrInsert(dictionary, "synthetic metadata") }
        StoredMetadataCompressor(dictId, dictionary).use { compressor ->
            sql { c ->
                c.createStatement().use { it.execute("delete from query_entries where organism = '$ORGANISM'") }
                c.prepareStatement(
                    "insert into query_entries (organism, id, accession, version, accession_version, " +
                        "metadata_zstd, metadata_dict_id) values (?, ?, ?, ?, ?, ?, ?)",
                ).use { ps ->
                    rows.forEachIndexed { i, row ->
                        val m = data.metadataOf(row)
                        ps.setString(1, ORGANISM)
                        ps.setInt(2, row.id)
                        ps.setString(3, m["accession"] as String)
                        ps.setLong(4, m["version"] as Long)
                        ps.setString(5, m["accessionVersion"] as String)
                        ps.setBytes(6, compressor.compress(json[i]))
                        ps.setInt(7, dictId)
                        ps.addBatch()
                        if (i % 5_000 == 4_999) ps.executeBatch()
                    }
                    ps.executeBatch()
                }
                c.createStatement().use { it.execute("analyze query_entries") }
            }
        }
        return InMemoryOrganismIndex.build(data.schema, rows)
    }

    /** one request: kind (for the report) and path + query */
    private class Request(val kind: String, val uri: String)

    private fun mix(seed: Int, count: Int = requestCount): List<Request> {
        val random = Random(seed)
        fun zipf(n: Int) = (n * Math.pow(random.nextDouble(), 3.0)).toInt().coerceAtMost(n - 1)
        val latest = "versionStatus=LATEST_VERSION&isRevocation=false"
        fun filters(): String {
            val parts = mutableListOf(latest)
            if (random.nextDouble() < 0.5) parts.add("country=Country${zipf(200)}")
            if (random.nextDouble() < 0.2) parts.add("pangoLineage=L.${zipf(2_000)}")
            if (random.nextDouble() < 0.2) parts.add("dateFrom=${2021 + zipf(4)}-01-01")
            return parts.joinToString("&")
        }
        val tableFields = "accessionVersion,country,division,date,pangoLineage,host,submitter"
        return List(count) {
            val p = random.nextDouble()
            val base = "/$ORGANISM/sample"
            when {
                p < 0.25 -> Request("search count", "$base/aggregated?${filters()}")

                p < 0.50 -> Request(
                    "search table (100 rows)",
                    "$base/details?${filters()}&fields=$tableFields&limit=100&offset=${100 * zipf(5)}" +
                        "&orderBy=date:descending",
                )

                p < 0.70 -> Request(
                    "autocomplete options",
                    "$base/aggregated?${filters()}&fields=${listOf("country", "division", "host", "pangoLineage")[
                        zipf(4),
                    ]}",
                )

                p < 0.90 -> Request(
                    "sequence page (1 record)",
                    "$base/details?accessionVersion=LOC_%07d.1".format(random.nextInt(entries)),
                )

                p < 0.95 -> Request(
                    "mutations (lineage)",
                    "$base/nucleotideMutations?$latest&pangoLineage=L.${zipf(2_000)}&minProportion=0.05",
                )

                else -> Request(
                    "metadata download (country)",
                    "$base/details?$latest&country=Country${zipf(200)}&dataFormat=tsv&downloadAsFile=true",
                )
            }
        }
    }

    private fun mockMvc(index: OrganismIndex, cache: ResponseCache?): MockMvc {
        val schemas = mockk<QuerySchemaRegistry>()
        every { schemas.get(any()) } returns null
        every { schemas.get(ORGANISM) } returns data.schema
        val provider = object : OrganismIndexProvider {
            override fun get(organism: String): OrganismIndex = index
        }
        return MockMvcBuilders.standaloneSetup(
            LapisQueryController(schemas, provider, DefaultQueryRequestParser(), store, cache),
        )
            .setControllerAdvice(LapisExceptionHandler(schemas))
            .build()
    }

    private class Stats(val ms: MutableList<Double> = mutableListOf(), var hits: Int = 0, var bytes: Long = 0)

    private fun replay(name: String, mvc: MockMvc, requests: List<Request>, out: StringBuilder) {
        // warm up the JIT and Postgres caches on another sample of the same mix
        mix(seed = 2, count = 300).forEach { mvc.perform(get(it.uri).header("Accept-Encoding", "gzip")).andReturn() }
        val stats = LinkedHashMap<String, Stats>()
        val started = System.nanoTime()
        for (request in requests) {
            val t = System.nanoTime()
            val first = mvc.perform(get(request.uri).header("Accept-Encoding", "gzip")).andReturn()
            val result = if (first.request.isAsyncStarted) mvc.perform(asyncDispatch(first)).andReturn() else first
            val ms = (System.nanoTime() - t) / 1e6
            check(result.response.status == 200) { "${request.uri}: ${result.response.status}" }
            val s = stats.getOrPut(request.kind) { Stats() }
            s.ms.add(ms)
            s.bytes += result.response.contentAsByteArray.size
            if (result.response.getHeaders("Server-Timing").any { it.contains("cache;desc") }) s.hits++
        }
        val totalMs = (System.nanoTime() - started) / 1e6
        fun pct(values: List<Double>, q: Double) = values.sorted()[((values.size - 1) * q).toInt()]
        for ((kind, s) in stats + (
            "all" to Stats(
                stats.values.flatMap { it.ms }.toMutableList(),
                stats.values.sumOf { it.hits },
                stats.values.sumOf { it.bytes },
            )
            )) {
            val line = "%s\t%s\t%d\t%.1f\t%.2f\t%.2f\t%.2f\t%.0f".format(
                name,
                kind,
                s.ms.size,
                100.0 * s.hits / s.ms.size,
                pct(s.ms, 0.5),
                pct(s.ms, 0.95),
                s.ms.average(),
                s.bytes / 1e3 / s.ms.size,
            )
            println("bench $line")
            out.append(line).append('\n')
        }
        println("bench $name total %.0f ms".format(totalMs))
        out.append("$name\ttotal wall ms\t${requests.size}\t\t\t\t%.0f\t\n".format(totalMs))
    }

    @Test
    fun replay() {
        val loadStart = System.nanoTime()
        val index = load()
        println("bench loaded $entries entries in %.0f ms".format((System.nanoTime() - loadStart) / 1e6))
        val requests = mix(seed = 1)
        val out = StringBuilder("config\tkind\trequests\thit_pct\tp50_ms\tp95_ms\tmean_ms\tmean_kB\n")
        replay("no cache", mockMvc(index, null), requests, out)
        for (mb in listOf(64L, 500L)) {
            val cache = ResponseCache(
                ResponseCacheProperties(memorySize = DataSize.ofMegabytes(mb)),
                SimpleMeterRegistry(),
                scheduleSweeps = false,
            )
            cache.use { replay("cache ${mb}MB", mockMvc(index, it), requests, out) }
        }
        System.getenv("CACHE_BENCHMARK_OUT")?.let { File(it).writeText(out.toString()) }
    }

    private companion object {
        const val ORGANISM = "synthetic"
    }
}

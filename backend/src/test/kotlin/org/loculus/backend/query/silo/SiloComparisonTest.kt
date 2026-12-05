package org.loculus.backend.query.silo

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.loculus.backend.query.QueryEngineProperties
import org.loculus.backend.query.QuerySchemaRegistry
import org.loculus.backend.query.api.LapisQueryExecutor
import org.loculus.backend.query.api.MutationTables
import org.loculus.backend.query.api.Table
import org.loculus.backend.query.api.TableShape
import org.loculus.backend.query.api.textValue
import org.loculus.backend.query.filter.StringEquals
import org.loculus.backend.query.index.InMemoryOrganismIndex
import org.loculus.backend.query.index.IndexRow
import org.loculus.backend.query.index.SyntheticData
import org.loculus.backend.query.request.Endpoint
import org.loculus.backend.query.request.LapisRequestParser
import org.loculus.backend.query.request.QueryRequest
import org.loculus.backend.query.schema.Alphabet
import org.loculus.backend.query.schema.FieldType
import org.loculus.backend.query.schema.MutationCode
import org.loculus.backend.query.schema.SequenceType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.nio.file.Files
import java.time.Duration

/**
 * Sends the same parsed LAPIS requests to the in-memory index and, rendered by [SiloQuery], to a real SILO, both
 * loaded with the same [SyntheticData] rows, and compares the result tables cell by cell.
 *
 *   QUERY_SILO_COMPARISON=1 [SILO_COMPARISON_ENTRIES=20000] [SILO_IMAGE=ghcr.io/genspectrum/lapis-silo:0.14.3] \
 *   ./gradlew test --tests '*SiloComparisonTest'
 *
 * Needs Docker. Every 37th row has a null host, so null semantics (`!`, regex, ranges) are compared too.
 * SILO_INPUT_DIR keeps SILO's input files there; SILO_URL uses an already running SILO instead of a container.
 */
@EnabledIfEnvironmentVariable(named = "QUERY_SILO_COMPARISON", matches = "1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SiloComparisonTest {
    private val entries = System.getenv("SILO_COMPARISON_ENTRIES")?.toInt() ?: 20_000
    private val image = System.getenv("SILO_IMAGE") ?: "ghcr.io/genspectrum/lapis-silo:0.14.3"
    private val data = SyntheticData()
    private val schema = data.schema
    private lateinit var rows: List<IndexRow>
    private lateinit var index: InMemoryOrganismIndex
    private var silo: GenericContainer<*>? = null
    private lateinit var backend: SiloBackend
    private val keepInput = System.getenv("SILO_INPUT_DIR")
    private val inputDir: File = keepInput?.let { File(it).apply { mkdirs() } }
        ?: Files.createTempDirectory("silo-comparison").toFile()

    @BeforeAll
    fun setUp() {
        val hostIndex = schema.metadata.indexOfFirst { it.name == "host" }
        rows = (0 until entries).map { id -> data.row(id).also { if (id % 37 == 0) it.values[hostIndex] = null } }
        index = InMemoryOrganismIndex.build(schema, rows)
        SiloInput.write(data, rows, inputDir)
        System.getenv("SILO_URL")?.let {
            backend = SiloBackend(SiloClient(it))
            return
        }
        val container = GenericContainer(DockerImageName.parse(image))
            .withFileSystemBind(inputDir.absolutePath, "/input", BindMode.READ_ONLY)
            .withCreateContainerCmdModifier { it.withEntrypoint("sh") }
            .withCommand(
                "-c",
                "/app/silo preprocessing --preprocessing-config /input/preprocessing_config.yaml " +
                    "&& /app/silo api --data-directory /data --api-port 8081",
            )
            .withExposedPorts(8081)
            .withLogConsumer { print("silo: ${it.utf8String}") }
            .waitingFor(Wait.forHttp("/info").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(5)))
        container.start()
        silo = container
        backend = SiloBackend(SiloClient("http://${container.host}:${container.getMappedPort(8081)}"))
    }

    @AfterAll
    fun tearDown() {
        silo?.stop()
        if (keepInput == null) inputDir.deleteRecursively()
    }

    fun cases(): List<Case> = SiloComparisonCases.all(data, rows)

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `SILO and the index give the same result`(case: Case) {
        val request = LapisRequestParser.parse(schema, case.endpoint, null, case.params, isGet = !case.json)
        val expected = engineTable(request)
        val actual = backend.table(schema, request)
        assertEquals(expected.shape.columns, actual.shape.columns, "columns")
        val ordered = request.orderBy.isNotEmpty() || request.endpoint == Endpoint.DETAILS
        assertEquals(cells(expected, ordered), cells(actual, ordered), "rows of ${SiloQuery.render(request, schema)}")
        assert(expected.rows.isNotEmpty() || case.mayBeEmpty) { "no rows: the case tests nothing" }
    }

    @Test
    fun `the silo route answers like LAPIS`() {
        val siloUrl = System.getenv("SILO_URL") ?: silo!!.let { "http://${it.host}:${it.getMappedPort(8081)}" }
        val registry = mockk<QuerySchemaRegistry>()
        every { registry.get("synthetic") } returns schema
        val controller = SiloLapisController(registry, QueryEngineProperties(siloUrlTemplate = siloUrl))
        val request = MockHttpServletRequest("GET", "/synthetic/silo/sample/aggregated").apply {
            addParameter("country", "Country3")
            addParameter("fields", "host")
            addParameter("orderBy", "host")
        }
        val response = MockHttpServletResponse()
        controller.query("synthetic", "aggregated", request, response)

        val body = ObjectMapper().readTree(response.contentAsByteArray)
        val expected = index.aggregate(index.evaluate(StringEquals("country", "Country3")), listOf("host"))
            .sortedBy { it.values[0] as String? ?: "" }
        assertEquals(expected.map { it.count }, body["data"].map { it["count"].asLong() })
        assertEquals("application/json", response.contentType)
    }

    private fun cells(table: Table, ordered: Boolean): List<List<String?>> {
        val rows = table.rows.map { row -> row.map { textValue(it) } }
        return if (ordered) rows else rows.sortedBy { it.joinToString("\u0000") }
    }

    private fun engineTable(request: QueryRequest): Table {
        val ids = index.evaluate(request.filter)
        return when (request.endpoint) {
            Endpoint.AGGREGATED -> LapisQueryExecutor.aggregated(request, index.aggregate(ids, request.fields))

            Endpoint.DETAILS -> {
                val fields = request.fields.ifEmpty { schema.metadata.map { it.name } }
                val positions = fields.map { f -> schema.metadata.indexOfFirst { it.name == f } }
                val selected = index.select(ids, request.orderBy, request.random, request.offset, request.limit)
                Table(
                    TableShape(fields),
                    selected.map { id ->
                        Array(fields.size) { i ->
                            val value = rows[id].values[positions[i]]
                            if (schema.metadata[positions[i]].type == FieldType.DATE && value is Int) {
                                java.time.LocalDate.ofEpochDay(value.toLong()).toString()
                            } else {
                                value
                            }
                        }
                    },
                )
            }

            Endpoint.NUCLEOTIDE_MUTATIONS, Endpoint.AMINO_ACID_MUTATIONS -> {
                val type = if (request.endpoint == Endpoint.NUCLEOTIDE_MUTATIONS) {
                    SequenceType.NUCLEOTIDE
                } else {
                    SequenceType.AMINO_ACID
                }
                MutationTables.mutations(schema, type, index.mutations(ids, type, request.minProportion), request)
            }

            Endpoint.NUCLEOTIDE_INSERTIONS, Endpoint.AMINO_ACID_INSERTIONS -> {
                val type = if (request.endpoint == Endpoint.NUCLEOTIDE_INSERTIONS) {
                    SequenceType.NUCLEOTIDE
                } else {
                    SequenceType.AMINO_ACID
                }
                MutationTables.insertions(schema, type, index.insertions(ids, type), request)
            }

            else -> error("not compared: ${request.endpoint}")
        }
    }
}

data class Case(
    val name: String,
    val endpoint: Endpoint,
    val params: Map<String, List<Any?>>,
    val json: Boolean = false,
    val mayBeEmpty: Boolean = false,
) {
    override fun toString() = name
}

/** Writes [SyntheticData] rows in SILO's input format: database config, reference genomes, NDJSON. */
object SiloInput {
    private val mapper = ObjectMapper()

    fun write(data: SyntheticData, rows: List<IndexRow>, dir: File) {
        val schema = data.schema
        File(dir, "database_config.yaml").writeText(
            buildString {
                appendLine("schema:")
                appendLine("  instanceName: synthetic")
                appendLine("  metadata:")
                schema.metadata.forEach { field ->
                    appendLine("    - name: ${field.name}")
                    appendLine("      type: ${siloType(field.type)}")
                    if (field.generateIndex) appendLine("      generateIndex: true")
                }
                appendLine("  primaryKey: ${schema.primaryKey}")
            },
        )
        File(dir, "preprocessing_config.yaml").writeText(
            """
            inputDirectory: /input
            outputDirectory: /data
            databaseConfig: /input/database_config.yaml
            referenceGenomeFilename: reference_genomes.json
            ndjsonInputFilename: input.ndjson
            withoutUnalignedSequences: true
            """.trimIndent() + "\n",
        )
        File(dir, "reference_genomes.json").writeText(
            mapper.writeValueAsString(
                mapOf(
                    "nucleotideSequences" to schema.nucleotideSequences.map {
                        mapOf("name" to it.name, "sequence" to it.reference)
                    },
                    "genes" to schema.genes.map { mapOf("name" to it.name, "sequence" to it.reference) },
                ),
            ),
        )
        File(dir, "input.ndjson").bufferedWriter().use { out ->
            rows.forEach { row ->
                out.write(mapper.writeValueAsString(record(data, row)))
                out.write("\n")
            }
        }
    }

    private fun siloType(type: FieldType) = when (type) {
        FieldType.STRING -> "string"
        FieldType.INT -> "int"
        FieldType.FLOAT -> "float"
        FieldType.DATE -> "date"
        FieldType.BOOLEAN -> "boolean"
    }

    private fun record(data: SyntheticData, row: IndexRow): Map<String, Any?> {
        val schema = data.schema
        val record = LinkedHashMap<String, Any?>()
        schema.metadata.forEachIndexed { i, field ->
            val value = row.values[i]
            record[field.name] = if (field.type == FieldType.DATE && value is Int) {
                java.time.LocalDate.ofEpochDay(value.toLong()).toString()
            } else {
                value
            }
        }
        val sequences = schema.allSequences().associate { it.index to it.reference.toCharArray() }
        row.mutations.forEach { code ->
            val sequence = schema.allSequences().first { it.index == MutationCode.seqIndex(code) }
            sequences.getValue(sequence.index)[MutationCode.position(code) - 1] =
                sequence.alphabet.symbols[MutationCode.symbolIndex(code)]
        }
        row.missing.toList().chunked(3).forEach { (seqIndex, start, end) ->
            val sequence = schema.allSequences().first { it.index == seqIndex }
            val chars = sequences.getValue(seqIndex)
            for (p in start until minOf(end, chars.size + 1)) chars[p - 1] = sequence.alphabet.missingSymbol
        }
        val insertions = row.insertions.groupBy({ it.substringBefore(':').toInt() }, { it.substringAfter(':') })
        schema.allSequences().forEach { sequence ->
            record[sequence.name] = mapOf(
                "sequence" to String(sequences.getValue(sequence.index)),
                "insertions" to (insertions[sequence.index] ?: emptyList()),
            )
        }
        return record
    }
}

/** The compared requests: every filter kind, each endpoint the SILO back end serves. */
object SiloComparisonCases {
    private fun get(vararg pairs: Pair<String, String>) = pairs.groupBy({ it.first }, { it.second as Any? })

    fun all(data: SyntheticData, rows: List<IndexRow>): List<Case> {
        val schema = data.schema
        val nuc = data.nuc
        // a mutation of the most frequent lineage, so filters on it match many rows
        val nucCode = data.lineageMutations[0].first { MutationCode.seqIndex(it) == nuc.index }
        val nucPosition = MutationCode.position(nucCode)
        val nucRef = nuc.reference[nucPosition - 1]
        val nucTo = Alphabet.NUCLEOTIDE.symbols[MutationCode.symbolIndex(nucCode)]
        val aaCode = data.lineageMutations[0].first { MutationCode.seqIndex(it) != nuc.index }
        val gene = schema.genes.first { it.index == MutationCode.seqIndex(aaCode) }
        val aaPosition = MutationCode.position(aaCode)
        val aaTo = Alphabet.AMINO_ACID.symbols[MutationCode.symbolIndex(aaCode)]
        val otherNuc = data.lineageMutations[1].first { MutationCode.seqIndex(it) == nuc.index }
        val otherPosition = MutationCode.position(otherNuc)
        val otherTo = Alphabet.NUCLEOTIDE.symbols[MutationCode.symbolIndex(otherNuc)]
        val latest = arrayOf("versionStatus" to "LATEST_VERSION", "isRevocation" to "false")
        val agg = Endpoint.AGGREGATED
        return listOf(
            Case("count all", agg, get()),
            Case("count latest", agg, get(*latest)),
            Case("group by country", agg, get("fields" to "country")),
            Case("group by host (with nulls)", agg, get("fields" to "host")),
            Case("group by country and date, latest", agg, get(*latest, "fields" to "country,date")),
            Case("string equals", agg, get("country" to "Country3", "fields" to "host")),
            Case("several values of one field", agg, get("country" to "Country1", "country" to "Country2")),
            Case("is null", agg, get("host" to "null")),
            Case("date range", agg, get("dateFrom" to "2022-01-01", "dateTo" to "2022-06-30", "fields" to "country")),
            Case("date from only", agg, get("dateFrom" to "2024-06-01")),
            Case("date equals", agg, get("date" to "2022-03-04")),
            Case("int range", agg, get("versionFrom" to "2", "fields" to "version")),
            Case("int equals", agg, get("groupId" to "3")),
            Case("boolean", agg, get("isRevocation" to "true")),
            Case("regex", agg, get("division.regex" to "Division1[0-9]$", "fields" to "division")),
            Case("regex on a field with nulls", agg, get("host.regex" to "^(Host1|)$")),
            Case("advanced: or and not", agg, get("advancedQuery" to "country=Country1 or not host=Host2")),
            Case("advanced: not on nulls", agg, get("advancedQuery" to "not host=Host1", "fields" to "host")),
            Case("advanced: is null", agg, get("advancedQuery" to "host=null or country=Country0")),
            Case(
                "advanced: n-of",
                agg,
                get("advancedQuery" to "[2-of: country=Country0, host=Host0, ${nucRef}$nucPosition$nucTo]"),
            ),
            Case(
                "advanced: exactly-n-of",
                agg,
                get("advancedQuery" to "[exactly-1-of: country=Country0, host=Host0]"),
            ),
            Case("nucleotide mutation", agg, get("nucleotideMutations" to "$nucPosition$nucTo", "fields" to "country")),
            Case("nucleotide reference symbol", agg, get("nucleotideMutations" to "$otherPosition.")),
            Case("has mutation", agg, get("advancedQuery" to "${nucRef}$nucPosition")),
            Case("deletion", agg, get("advancedQuery" to "$otherPosition-"), mayBeEmpty = true),
            Case("maybe", agg, get("advancedQuery" to "maybe($otherPosition$otherTo)")),
            Case("missing symbol", agg, get("advancedQuery" to "1N")),
            Case("amino acid mutation", agg, get("aminoAcidMutations" to "${gene.name}:$aaPosition$aaTo")),
            Case(
                "amino acid with a nucleotide filter",
                agg,
                get("advancedQuery" to "${gene.name}:$aaPosition$aaTo and not $otherPosition$otherTo"),
            ),
            Case(
                "insertion with wildcard",
                agg,
                get("nucleotideInsertions" to "ins_${firstInsertionPosition(rows)}:?"),
            ),
            Case(
                "details, ordered by accession",
                Endpoint.DETAILS,
                get(
                    "country" to "Country3",
                    "fields" to "accessionVersion,country,date,host",
                    "orderBy" to "accessionVersion",
                    "limit" to "50",
                ),
            ),
            Case(
                "details, ordered by date descending, paged",
                Endpoint.DETAILS,
                mapOf(
                    "versionStatus" to listOf("LATEST_VERSION"),
                    "fields" to listOf("accessionVersion", "date", "version", "isRevocation"),
                    "orderBy" to listOf(
                        mapOf("field" to "date", "type" to "descending"),
                        mapOf("field" to "accessionVersion", "type" to "ascending"),
                    ),
                    "offset" to listOf(30),
                    "limit" to listOf(20),
                ),
                json = true,
            ),
            Case("nucleotide mutations, 5 %", Endpoint.NUCLEOTIDE_MUTATIONS, get("country" to "Country0")),
            Case(
                "nucleotide mutations, 0.1 %, ordered",
                Endpoint.NUCLEOTIDE_MUTATIONS,
                get(
                    "host" to "Host1",
                    "minProportion" to "0.001",
                    "orderBy" to "proportion,mutation",
                    "limit" to "100",
                ),
            ),
            Case("amino acid mutations", Endpoint.AMINO_ACID_MUTATIONS, get("country" to "Country1")),
            Case("nucleotide insertions", Endpoint.NUCLEOTIDE_INSERTIONS, get()),
        )
    }

    private fun firstInsertionPosition(rows: List<IndexRow>): Int =
        rows.firstNotNullOf { it.insertions.firstOrNull() }.split(':')[1].toInt()
}

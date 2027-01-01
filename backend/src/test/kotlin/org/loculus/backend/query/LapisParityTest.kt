package org.loculus.backend.query

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.github.luben.zstd.ZstdInputStream
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.loculus.backend.config.ReferenceGenome
import org.loculus.backend.types.ReleasedData
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * Compares the query engine with a real LAPIS instance, on the same released data. Opt-in:
 *
 *   LAPIS_PARITY_DIR=dir LAPIS_PARITY_URL=https://lapis.pathoplexus.org LAPIS_PARITY_ORGANISMS=cchf,west-nile \
 *     ./gradlew test --tests '*LapisParityTest*'
 *
 * The directory holds, per organism, `<organism>.ndjson.zst` (the backend's get-released-data), and the LAPIS
 * instance's `<organism>.dbconfig.json` (/sample/databaseConfig) and `<organism>.reference.json`
 * (/sample/referenceGenome). Lineage definitions are fetched from the LAPIS instance.
 */
@EnabledIfEnvironmentVariable(named = "LAPIS_PARITY_DIR", matches = ".+")
class LapisParityTest {
    private val mapper = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val dir = File(System.getenv("LAPIS_PARITY_DIR"))
    private val lapis = System.getenv("LAPIS_PARITY_URL") ?: "https://lapis.pathoplexus.org"

    @Test
    fun `query engine answers like LAPIS`() {
        val failures = System.getenv("LAPIS_PARITY_ORGANISMS").split(',').flatMap { check(it.trim()) }
        failures.forEach { println("DIFF $it") }
        assertTrue(failures.isEmpty(), "${failures.size} requests differ")
    }

    private fun check(organism: String): List<String> {
        val dbConfig = mapper.readValue<Map<String, Any?>>(File(dir, "$organism.dbconfig.json"))
        val reference = mapper.readValue<ReferenceGenome>(File(dir, "$organism.reference.json"))
        val schema = QuerySchema(OrganismQueryConfig(dbConfig).fields(), reference)
        val builder = RowBuilder(schema)
        val loadStart = System.currentTimeMillis()
        val released = LinkedHashMap<String, ReleasedData>()
        // the sequence requests use the first 40 rows: only their sequences are kept. Rows go through their stored
        // JSON form, as replicas read them from query_accessions
        val rows = ZstdInputStream(
            File(dir, "$organism.ndjson.zst").inputStream(),
        ).bufferedReader().lineSequence().mapIndexed {
                i,
                line,
            ->
            mapper.readValue<ReleasedData>(line).also { r ->
                if (i <
                    40
                ) {
                    released[r.metadata["accessionVersion"]!!.asText()] = r
                }
            }
        }.map(builder::build).map { builder.fromJson(mapper.valueToTree(it.toJson(schema))) }.toList()
        val lineages = schema.fields.filter { it.lineageIndex != null }.associate { field ->
            field.name to LineageIndex(mapper.readValue(get("$organism/sample/lineageDefinition/${field.name}")))
        }
        val data = OrganismData(schema, rows, 0, lineages)
        System.gc()
        val heapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_000_000
        println("$organism: ${rows.size} rows, loaded in ${System.currentTimeMillis() - loadStart} ms, heap $heapMb MB")
        println(
            "  per row: ${rows.sumOf { it.nucleotide.mutations.size } / rows.size} nucleotide and " +
                "${rows.sumOf { it.aminoAcid.mutations.size } / rows.size} amino acid mutations, " +
                "${rows.sumOf {
                    it.nucleotide.missing.size + it.aminoAcid.missing.size
                } / 3 / rows.size} missing runs, " +
                "${rows.sumOf { r -> r.values.count { it != null } } / rows.size} non-null values",
        )

        System.getenv("LAPIS_BENCH_SCALE")?.toInt()?.let { benchmark(organism, data, it) }
        val failures = mutableListOf<String>()
        for ((endpoint, body) in requests(organism, data)) {
            val expected = if (body.startsWith(
                    "?",
                )
            ) {
                link("$organism/sample/$endpoint$body")
            } else {
                post("$organism/sample/$endpoint", body)
            }
            val run = {
                try {
                    answer(data, released, endpoint, body)
                } catch (e: LapisException) {
                    """{"error":"${e.message}"}"""
                }
            }
            run() // warm-up, so that the time is the steady state
            val started = System.nanoTime()
            val actual = run()
            val ms = (System.nanoTime() - started) / 1_000_000
            val same = normalise(endpoint, expected) == normalise(endpoint, actual)
            println("${if (same) "ok  " else "DIFF"} $organism ${ms}ms $endpoint $body")
            if (!same) {
                failures +=
                    "$organism $endpoint $body\n  LAPIS:  ${expected.take(600)}\n  engine: ${actual.take(600)}"
            }
        }
        return failures
    }

    /** Times the filter-heavy requests on [scale] copies of the rows (LAPIS_BENCH_SCALE): median of 5 runs, in ms. */
    private fun benchmark(organism: String, data: OrganismData, scale: Int) {
        val big = OrganismData(data.schema, List(scale) { data.rows }.flatten(), 0, data.lineages)
        val requests = requests(organism, data).filter { (endpoint, _) -> !endpoint.contains("Sequences") }
        println("$organism x$scale: ${big.rows.size} rows")
        for ((endpoint, body) in requests) {
            val times = (1..6).map {
                val started = System.nanoTime()
                runCatching { answer(big, emptyMap(), endpoint, body) }
                (System.nanoTime() - started) / 1_000_000
            }.drop(1).sorted()
            println("bench ${times[2]}ms $endpoint $body".take(160))
        }
    }

    /** The answer of the query engine, through the same request parsing and formatting as the controller. */
    private fun answer(
        data: OrganismData,
        released: Map<String, ReleasedData>,
        endpoint: String,
        body: String,
    ): String {
        val params: Map<String, List<Any?>> = if (body.startsWith("?")) {
            body.drop(1).split('&').map {
                it.split('=', limit = 2).map { part -> URLDecoder.decode(part, Charsets.UTF_8) }
            }
                .groupBy({ it[0] }, { it[1] })
        } else {
            mapper.readValue<Map<String, Any?>>(body).mapValues { (_, v) -> if (v is List<*>) v else listOf(v) }
        }
        val request = LapisRequest(params, data)
        val queries = LapisQueries(data)
        val out = ByteArrayOutputStream()
        val path = endpoint.split('/')
        val tableQueries = mapOf<String, () -> Table>(
            "details" to { queries.details(request) },
            "aggregated" to { queries.aggregated(request) },
            "nucleotideMutations" to { queries.mutations(request, true) },
            "aminoAcidMutations" to { queries.mutations(request, false) },
            "nucleotideInsertions" to { queries.insertions(request, true) },
            "aminoAcidInsertions" to { queries.insertions(request, false) },
        )
        tableQueries[path[0]]?.let {
            writeTable(it(), request.dataFormat ?: "JSON", emptyMap<String, Any>(), mapper, out)
            return out.toString()
        }
        val pick: (ReleasedData) -> Map<String, String?> = when (path[0]) {
            "unalignedNucleotideSequences" -> { r -> r.unalignedNucleotideSequences }
            "alignedNucleotideSequences" -> { r -> r.alignedNucleotideSequences }
            else -> { r -> r.alignedAminoAcidSequences }
        }
        val names = sequenceNames(data.schema, path[0], path.getOrNull(1), request)
        val template = fastaHeaderTemplate(data.schema, path[0], path.getOrNull(1), request)
        val primaryKey = data.schema.index.getValue("accessionVersion")
        val entries = queries.page(request).asSequence().map {
            it to
                pick(released.getValue(it.values[primaryKey] as String))
        }
        writeSequences(entries, names, request.dataFormat ?: "FASTA", template, data, mapper, out)
        return out.toString()
    }

    /** Requests covering the filters and outputs the website uses, built from values present in the data. */
    private fun requests(organism: String, data: OrganismData): List<Pair<String, String>> {
        val schema = data.schema
        fun firstValue(type: FieldType, exclude: Set<String> = emptySet()) = schema.fields.filter {
            it.type == type &&
                it.name !in exclude
        }
            .firstNotNullOfOrNull { f ->
                data.rows.firstNotNullOfOrNull { it.values[schema.index.getValue(f.name)] }?.let {
                    f.name to
                        it
                }
            }
        val (stringField, stringValue) = firstValue(
            FieldType.STRING,
            setOf("accessionVersion", "accession", "submissionId", "submitter"),
        )!!
        val (dateField, dateValue) = firstValue(FieldType.DATE)!!
        val (intField, intValue) = firstValue(FieldType.INT, setOf("version"))!!
        val (floatField, floatValue) = firstValue(FieldType.FLOAT)!!
        val country = data.rows.firstNotNullOfOrNull { it.values[schema.index.getValue("geoLocCountry")] }
        val topMutation = mapper.readTree(
            post("$organism/sample/nucleotideMutations", """{"minProportion":0.3,"limit":1}"""),
        )["data"][0]
        val topAaMutation = mapper.readTree(
            post("$organism/sample/aminoAcidMutations", """{"minProportion":0.3,"limit":1}"""),
        )["data"][0]
        val topInsertion = mapper.readTree(
            post(
                "$organism/sample/nucleotideInsertions",
                """{"orderBy":[{"field":"count","type":"descending"}],"limit":1}""",
            ),
        )["data"][0]
        val accessions = data.rows.take(40).map { it.values[schema.index.getValue("accessionVersion")] }
        val ten = mapper.writeValueAsString(accessions.take(10))
        val lineage = schema.fields.firstOrNull { it.lineageIndex != null }?.let { f ->
            data.rows.firstNotNullOfOrNull { it.values[schema.index.getValue(f.name)] }?.let { f.name to it }
        }
        val single = if (schema.isMultiSegmented) "/${schema.nucleotideNames.last()}" else ""
        val gene = schema.geneNames.last()
        val ten10 = accessions.take(10)
        val firstLast = listOf(
            schema.nucleotideNames.first(),
            schema.nucleotideNames.last(),
        ).distinct().joinToString(",")
        return listOf(
            "aggregated" to "{}",
            "aggregated" to """{"fields":["geoLocCountry"]}""",
            "aggregated" to """{"fields":["versionStatus","isRevocation","dataUseTerms"]}""",
            "aggregated" to
                """{"fields":["geoLocCountry"],"orderBy":[{"field":"count","type":"descending"},"geoLocCountry"],"limit":3}""",
            "aggregated" to """{"geoLocCountry":"$country","versionStatus":"LATEST_VERSION","isRevocation":false}""",
            "aggregated" to """{"geoLocCountry":["$country",null]}""",
            "aggregated" to """{"${dateField}From":"$dateValue"}""",
            "aggregated" to """{"${dateField}To":"$dateValue","${intField}From":$intValue}""",
            "aggregated" to """{"${floatField}From":$floatValue}""",
            "aggregated" to """{"$stringField":"$stringValue"}""",
            "aggregated" to """{"$stringField.regex":"(?i)${stringValue.toString().take(3)}"}""",
            "aggregated" to
                """{"advancedQuery":"(geoLocCountry.regex='(?i)${country.toString().take(
                    2,
                )}' or $stringField.regex='(?i)a') and !isNull($dateField)"}""",
            "aggregated" to """{"nucleotideMutations":["${topMutation["mutation"].asText()}"]}""",
            "aggregated" to """{"nucleotideMutations":["${topMutation["mutation"].asText().dropLast(1)}"]}""",
            "aggregated" to """{"nucleotideMutations":["${topMutation["mutation"].asText().dropLast(1)}."]}""",
            "aggregated" to """{"aminoAcidMutations":["${topAaMutation["mutation"].asText()}"]}""",
            "aggregated" to """{"nucleotideInsertions":["${topInsertion["insertion"].asText()}"]}""",
            "aggregated" to
                """{"nucleotideMutations":["${topMutation["mutation"].asText()}"],"geoLocCountry":"$country"}""",
            "aggregated" to
                """{"fields":["geoLocCountry"],"aminoAcidMutations":["${topAaMutation["mutation"].asText()}"]}""",
            "aggregated" to """{"unknownField":"x"}""",
            "details" to
                """{"fields":["accessionVersion","$stringField","$dateField","$intField","$floatField","isRevocation"],"orderBy":["accessionVersion"],"limit":100}""",
            "details" to
                """{"orderBy":[{"field":"$dateField","type":"descending"},"accessionVersion"],"limit":20,"offset":5}""",
            "details" to
                """{"accessionVersion":$ten,"fields":["accessionVersion","$stringField"],"dataFormat":"tsv","orderBy":["accessionVersion"]}""",
            "details" to
                """{"accessionVersion":$ten,"fields":["accessionVersion","authors","$floatField"],"dataFormat":"csv","orderBy":["accessionVersion"]}""",
            "nucleotideMutations" to "{}",
            "nucleotideMutations" to """{"minProportion":0.001,"geoLocCountry":"$country"}""",
            "nucleotideMutations" to """{"accessionVersion":"${accessions[3]}"}""",
            "aminoAcidMutations" to "{}",
            "aminoAcidMutations" to """{"minProportion":0.001,"versionStatus":"LATEST_VERSION"}""",
            "aminoAcidMutations" to
                """{"accessionVersion":"${accessions[3]}","orderBy":[{"field":"proportion","type":"descending"},"mutation"],"limit":5}""",
            "nucleotideInsertions" to "{}",
            "aminoAcidInsertions" to "{}",
            "unalignedNucleotideSequences$single" to """{"accessionVersion":$ten}""",
            "unalignedNucleotideSequences$single" to
                """{"accessionVersion":$ten,"fastaHeaderTemplate":"{accessionVersion}|{geoLocCountry}|{.segment}"}""",
            "alignedNucleotideSequences$single" to """{"accessionVersion":$ten,"dataFormat":"JSON"}""",
            "unalignedNucleotideSequences" to """{"accessionVersion":$ten,"dataFormat":"NDJSON"}""",
            "alignedAminoAcidSequences/$gene" to """{"accessionVersion":$ten}""",
            // the download dialog's links (GET): all segments as one FASTA, or some of them, rich headers, metadata
            "unalignedNucleotideSequences" to query("accessionVersion" to ten10, "dataFormat" to listOf("fasta")),
            "unalignedNucleotideSequences" to query("accessionVersion" to ten10, "segments" to listOf(firstLast)),
            "unalignedNucleotideSequences" to query(
                "accessionVersion" to ten10,
                "segments" to listOf(firstLast),
                "fastaHeaderTemplate" to listOf("{accessionVersion}|{geoLocCountry}"),
            ),
            "alignedNucleotideSequences" to
                query("accessionVersion" to ten10, "fastaHeaderTemplate" to listOf("{accessionVersion}|{.segment}")),
            "details" to query(
                "accessionVersion" to ten10,
                "fields" to listOf("accessionVersion,geoLocCountry"),
                "dataFormat" to listOf("tsv"),
                "dataUseTerms" to listOf("OPEN"),
                "downloadAsFile" to listOf("true"),
                "downloadFileBasename" to listOf("x"),
            ),
            "details" to query(
                "accessionVersion" to ten10,
                "advancedQuery" to listOf("isNull(geoLocCountry) OR geoLocCountry='$country'"),
                "orderBy" to listOf("accessionVersion"),
                "dataFormat" to listOf("csv"),
            ),
        ) + (
            lineage?.let { (field, value) ->
                listOf(
                    "aggregated" to """{"$field":"$value"}""",
                    "aggregated" to """{"$field":"$value*"}""",
                    "aggregated" to """{"fields":["$field"]}""",
                )
            } ?: emptyList()
            )
    }

    private fun query(vararg params: Pair<String, List<Any?>>) = params.flatMap { (name, values) ->
        values.map { "$name=${URLEncoder.encode(it.toString(), Charsets.UTF_8)}" }
    }.joinToString("&", "?")

    /** data items (or FASTA records) as a sorted list of canonical strings; numbers rounded; errors as "error" */
    private fun normalise(endpoint: String, body: String): List<String> {
        val trimmed = body.trimStart()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith(">")) return trimmed.split("\n>").map { it.removePrefix(">").trim() }.sorted()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            // CSV / TSV / NDJSON: header first, then the lines sorted
            val lines = trimmed.lines().filter { it.isNotEmpty() }
            return if (lines.firstOrNull()?.startsWith("{") ==
                true
            ) {
                lines.map { canonical(mapper.readTree(it)) }.sorted()
            } else {
                listOf(lines.first()) +
                    lines.drop(1).sorted()
            }
        }
        val tree = mapper.readTree(trimmed)
        val items = (if (tree.isArray) tree else tree["data"]) ?: return listOf("error")
        val ordered = endpoint.startsWith("details")
        return items.map { canonical(it) }.let { if (ordered) it else it.sorted() }
    }

    private fun canonical(node: JsonNode): String = when {
        node.isObject -> node.properties().sortedBy {
            it.key
        }.joinToString(",", "{", "}") { "${it.key}=${canonical(it.value)}" }

        node.isFloatingPointNumber -> "%.9g".format(node.asDouble())

        node.isNumber -> node.asLong().toString()

        else -> node.toString()
    }

    private fun get(path: String) = http.send(
        HttpRequest.newBuilder(URI("$lapis/$path")).header("Accept", "application/json").build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body()

    /** a GET as a browser following a download link sends it: without asking for JSON */
    private fun link(path: String) =
        http.send(HttpRequest.newBuilder(URI("$lapis/$path")).build(), HttpResponse.BodyHandlers.ofString()).body()

    private fun post(path: String, body: String) = http.send(
        HttpRequest.newBuilder(
            URI("$lapis/$path"),
        ).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    ).body()
}

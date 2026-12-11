package org.loculus.backend.query

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * The LAPIS API as the Loculus website uses it, answered from [QueryEngineService]'s in-memory data:
 * `/{organism}/lapis/sample/{endpoint}` for GET (query string) and POST (JSON or form).
 */
private const val MAX_CACHED_BYTES = 256 * 1024

@Hidden
@RestController
@ConditionalOnProperty("loculus.query-engine.enabled", havingValue = "true")
@RequestMapping("/{organism}/lapis/sample", method = [RequestMethod.GET, RequestMethod.POST])
class LapisController(private val engine: QueryEngineService, private val objectMapper: ObjectMapper) {

    @RequestMapping("/details")
    fun details(@PathVariable organism: String, request: HttpServletRequest, response: HttpServletResponse) =
        table(organism, request, response) { q, r -> q.details(r) }

    @RequestMapping("/aggregated")
    fun aggregated(@PathVariable organism: String, request: HttpServletRequest, response: HttpServletResponse) =
        table(organism, request, response) { q, r -> q.aggregated(r) }

    @RequestMapping("/nucleotideMutations")
    fun nucleotideMutations(
        @PathVariable organism: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = table(organism, request, response) { q, r -> q.mutations(r, isNucleotide = true) }

    @RequestMapping("/aminoAcidMutations")
    fun aminoAcidMutations(@PathVariable organism: String, request: HttpServletRequest, response: HttpServletResponse) =
        table(organism, request, response) { q, r -> q.mutations(r, isNucleotide = false) }

    @RequestMapping("/nucleotideInsertions")
    fun nucleotideInsertions(
        @PathVariable organism: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = table(organism, request, response) { q, r -> q.insertions(r, isNucleotide = true) }

    @RequestMapping("/aminoAcidInsertions")
    fun aminoAcidInsertions(
        @PathVariable organism: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = table(organism, request, response) { q, r -> q.insertions(r, isNucleotide = false) }

    @RequestMapping("/unalignedNucleotideSequences", "/unalignedNucleotideSequences/{name}")
    fun unaligned(
        @PathVariable organism: String,
        @PathVariable(required = false) name: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = sequences(organism, name, request, response, "unalignedNucleotideSequences")

    @RequestMapping("/alignedNucleotideSequences", "/alignedNucleotideSequences/{name}")
    fun aligned(
        @PathVariable organism: String,
        @PathVariable(required = false) name: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = sequences(organism, name, request, response, "alignedNucleotideSequences")

    @RequestMapping("/alignedAminoAcidSequences/{name}")
    fun aminoAcids(
        @PathVariable organism: String,
        @PathVariable name: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = sequences(organism, name, request, response, "alignedAminoAcidSequences")

    @RequestMapping("/lineageDefinition/{field}")
    fun lineageDefinition(@PathVariable organism: String, @PathVariable field: String, response: HttpServletResponse) {
        val definition = engine.data(organism).lineages[field]?.definition
            ?: throw LapisException("'$field' has no lineage definition", 404)
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        objectMapper.writeValue(response.outputStream, definition)
    }

    @RequestMapping("/info")
    fun info(@PathVariable organism: String) = info(engine.data(organism))

    @ExceptionHandler(LapisException::class)
    fun error(e: LapisException, response: HttpServletResponse) {
        response.status = e.status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        objectMapper.writeValue(
            response.outputStream,
            mapOf(
                "error" to mapOf("status" to e.status, "detail" to e.message),
                "info" to mapOf("requestId" to UUID.randomUUID()),
            ),
        )
    }

    private fun info(data: OrganismData) = mapOf(
        "dataVersion" to data.dataVersion.toString(),
        "requestId" to UUID.randomUUID().toString(),
        "lapisVersion" to "loculus-query-engine",
    )

    private fun parse(organism: String, request: HttpServletRequest): Pair<OrganismData, LapisRequest> {
        val data = engine.data(organism)
        val params: Map<String, List<Any?>> = if (request.contentType?.startsWith(MediaType.APPLICATION_JSON_VALUE) ==
            true
        ) {
            objectMapper.readValue<Map<String, Any?>>(request.inputStream).mapValues { (_, v) ->
                if (v is List<*>) v else listOf(v)
            }
        } else {
            request.parameterMap.mapValues { (_, v) -> v.toList() }
        }
        return data to LapisRequest(params, data)
    }

    private fun table(
        organism: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
        query: (LapisQueries, LapisRequest) -> Table,
    ) {
        val (data, lapisRequest) = parse(organism, request)
        val format = lapisRequest.dataFormat ?: "JSON"
        if (format !in setOf("JSON", "CSV", "TSV")) throw LapisException("Unknown data format '$format'")
        val answer = { out: OutputStream ->
            writeTable(query(LapisQueries(data), lapisRequest), format, info(data), objectMapper, out)
        }
        // small answers are cached until the data changes; downloads and long lists are streamed
        val cacheable = !lapisRequest.downloadAsFile && lapisRequest.compression == null &&
            (!request.requestURI.endsWith("/details") || (lapisRequest.limit ?: Int.MAX_VALUE) <= 1000)
        if (!cacheable) return write(response, lapisRequest, data, format, answer)
        val key = "${request.requestURI} ${objectMapper.writeValueAsString(lapisRequest.params.toSortedMap())}"
        val body = synchronized(cache) { cache[key] }?.takeIf { it.first === data }?.second
            ?: ByteArrayOutputStream().also(answer).toByteArray().also { bytes ->
                if (bytes.size <= MAX_CACHED_BYTES) synchronized(cache) { cache[key] = data to bytes }
            }
        write(response, lapisRequest, data, format) { it.write(body) }
    }

    private val cache = object : LinkedHashMap<String, Pair<OrganismData, ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<OrganismData, ByteArray>>) =
            size > 1000
    }

    private fun sequences(
        organism: String,
        name: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
        kind: String,
    ) {
        val (data, lapisRequest) = parse(organism, request)
        val names = sequenceNames(data.schema, kind, name, lapisRequest)
        val format = lapisRequest.dataFormat ?: "FASTA"
        if (format !in setOf("FASTA", "JSON", "NDJSON")) throw LapisException("Unknown data format '$format'")
        val rows = LapisQueries(data).page(lapisRequest)
        write(response, lapisRequest, data, format) { out ->
            val entries = engine.sequences(organism, rows, data.schema, kind, names)
            writeSequences(
                entries,
                names,
                format,
                fastaHeaderTemplate(data.schema, kind, name, lapisRequest),
                data,
                objectMapper,
                out,
            )
        }
    }

    private fun write(
        response: HttpServletResponse,
        request: LapisRequest,
        data: OrganismData,
        format: String,
        body: (OutputStream) -> Unit,
    ) {
        val extension = format.lowercase()
        response.contentType = when (format) {
            "JSON" -> MediaType.APPLICATION_JSON_VALUE
            "NDJSON" -> "application/x-ndjson"
            "CSV" -> "text/csv"
            "TSV" -> "text/tab-separated-values"
            else -> "text/x-fasta"
        }
        response.setHeader("Lapis-Data-Version", data.dataVersion.toString())
        val suffix = when (request.compression) {
            null -> ""
            "gzip" -> ".gz".also { response.contentType = "application/gzip" }
            "zstd" -> ".zst".also { response.contentType = "application/zstd" }
            else -> throw LapisException("Unknown compression '${request.compression}'")
        }
        if (request.downloadAsFile) {
            val filename = "${request.downloadFileBasename ?: "data"}.$extension$suffix"
            response.setHeader("Content-Disposition", "attachment; filename=\"$filename\"")
        }
        val out = response.outputStream.let {
            when (request.compression) {
                "gzip" -> GZIPOutputStream(it)
                "zstd" -> ZstdCompressorOutputStream(it)
                else -> it
            }
        }
        body(out)
        out.close()
    }
}

/** JSON `{"data": [...], "info": ...}`, CSV or TSV, written item by item */
fun writeTable(table: Table, format: String, info: Any, objectMapper: ObjectMapper, out: OutputStream) {
    if (format == "JSON") {
        // ObjectMapper flushes after each value it writes: kept off the response, which would send each as a chunk
        val json = objectMapper.factory.createGenerator(out).disable(JsonGenerator.Feature.FLUSH_PASSED_TO_STREAM)
        json.writeStartObject()
        json.writeArrayFieldStart("data")
        table.rows.forEach { row ->
            json.writeStartObject()
            table.header.forEachIndexed { i, name ->
                json.writeFieldName(name)
                when (val value = row[i]) {
                    null -> json.writeNull()
                    is String -> json.writeString(value)
                    is Int -> json.writeNumber(value)
                    is Long -> json.writeNumber(value)
                    is Double -> json.writeNumber(value)
                    is Boolean -> json.writeBoolean(value)
                    else -> json.writeObject(value)
                }
            }
            json.writeEndObject()
        }
        json.writeEndArray()
        json.writeObjectField("info", info)
        json.writeEndObject()
        json.flush()
        return
    }
    val separator = if (format == "CSV") "," else "\t"
    val quote = { value: String ->
        if (value.contains(separator) || value.contains('"') ||
            value.contains('\n')
        ) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    }
    val writer = out.bufferedWriter()
    writer.write(table.header.joinToString(separator) { quote(it) } + "\n")
    table.rows.forEach { row -> writer.write(row.joinToString(separator) { quote(it?.toString() ?: "") } + "\n") }
    writer.flush()
}

/** The sequence named in the path; or those in the `segments` parameter; or all of the kind. */
fun sequenceNames(schema: QuerySchema, kind: String, pathName: String?, request: LapisRequest): List<String> {
    val available = if (kind == "alignedAminoAcidSequences") schema.geneNames else schema.nucleotideNames
    val wanted = pathName?.let { listOf(it) } ?: request.segments.ifEmpty { available }
    return wanted.map { name ->
        available.firstOrNull { it.equals(name, ignoreCase = true) }
            ?: throw LapisException("Unknown sequence name '$name'", 404)
    }
}

/** as LAPIS: without a sequence in the path, every segment of an entry is a record of its own, `accessionVersion|segment` */
fun fastaHeaderTemplate(schema: QuerySchema, kind: String, pathName: String?, request: LapisRequest) =
    request.fastaHeaderTemplate
        ?: if (pathName == null && kind != "alignedAminoAcidSequences" &&
            schema.isMultiSegmented
        ) {
            "{accessionVersion}|{.segment}"
        } else {
            "{accessionVersion}"
        }

/** FASTA (a record per sequence, skipping missing ones), or one JSON object per row with a key per sequence name */
fun writeSequences(
    entries: Sequence<Pair<Row, Map<String, String?>>>,
    names: List<String>,
    format: String,
    fastaHeaderTemplate: String,
    data: OrganismData,
    objectMapper: ObjectMapper,
    out: OutputStream,
) {
    val primaryKey = data.schema.index.getValue("accessionVersion")
    val writer = out.bufferedWriter()
    if (format == "JSON") writer.write("[")
    entries.forEachIndexed { i, (row, sequences) ->
        if (format == "FASTA") {
            for (name in names) {
                val sequence = sequences[name] ?: continue
                val header = Regex("""\{([^}]+)}""").replace(fastaHeaderTemplate) { match ->
                    val key = match.groupValues[1]
                    if (key == ".segment" ||
                        key == ".gene"
                    ) {
                        name
                    } else {
                        data.schema.index[key]?.let { row.values[it]?.toString() } ?: ""
                    }
                }
                writer.write(">$header\n$sequence\n")
            }
        } else {
            val item = linkedMapOf<String, Any?>("accessionVersion" to row.values[primaryKey])
            names.forEach { item[it] = sequences[it] }
            if (format == "JSON" && i > 0) writer.write(",")
            writer.write(objectMapper.writeValueAsString(item) + if (format == "NDJSON") "\n" else "")
        }
    }
    if (format == "JSON") writer.write("]")
    writer.flush()
}

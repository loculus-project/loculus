package org.loculus.backend.query

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.model.ReleasedDataModel
import org.loculus.backend.service.submission.CompressionService
import org.loculus.backend.types.Organism
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

private val log = KotlinLogging.logger { }

/**
 * Per organism, as the SILO importer gets them: `databaseConfig` is the LAPIS/SILO database config (only
 * `schema.metadata` is read), `lineageDefinitions` maps a lineage system to {pipeline version: URL of its definition
 * file}, and `hierarchicalFilters` maps a field to the URL of the service that builds its definition from the values
 * in use.
 */
data class OrganismQueryConfig(
    val databaseConfig: Map<String, Any?>,
    val lineageDefinitions: Map<String, Map<String, String>> = emptyMap(),
    val hierarchicalFilters: Map<String, String> = emptyMap(),
) {
    @Suppress("UNCHECKED_CAST")
    fun fields() = ((databaseConfig["schema"] as Map<String, Any?>)["metadata"] as List<Map<String, Any?>>).map {
        Field(
            name = it["name"] as String,
            type = FieldType.valueOf((it["type"] as String).uppercase()),
            lineageIndex = it["generateLineageIndex"] as String?,
        )
    }
}

private class OrganismState(val config: OrganismQueryConfig, val schema: QuerySchema) {
    @Volatile var data: OrganismData? = null
    var watermark: String? = null
    var loadedAt = 0L
    var loadedOn: LocalDate? = null
    var retryAfter = 0L
}

/**
 * Keeps the released data of every organism in memory and up to date. Triggers (migration V1.42) append every
 * accession whose released data may have changed to `released_data_changes`, with the id of the writing
 * transaction. Each backend replica reads the accessions written since its last look and reloads just those.
 *
 * "Since its last look" is a watermark: the oldest transaction still running when it last looked. Everything
 * committed before that is in its data; anything from a later transaction is read again, which is harmless.
 *
 * A full reload runs at startup, once a day (data use terms lapse by date, without a write), every
 * [fullReloadMinutes] (6 hours by default) as a safety net, and when a change is too large or brings an unknown
 * lineage. Each costs about what one get-released-data request does.
 */
@Service
@ConditionalOnProperty("loculus.query-engine.enabled", havingValue = "true")
class QueryEngineService(
    private val releasedDataModel: ReleasedDataModel,
    private val compressionService: CompressionService,
    private val backendConfig: BackendConfig,
    private val objectMapper: ObjectMapper,
    @Value("\${loculus.query-engine.config-path}") configPath: String,
    @Value("\${loculus.query-engine.full-reload-minutes:360}") private val fullReloadMinutes: Long,
) {
    private val states: Map<String, OrganismState> =
        objectMapper.readValue<Map<String, OrganismQueryConfig>>(File(configPath)).mapValues { (organism, config) ->
            OrganismState(
                config,
                QuerySchema(config.fields(), backendConfig.getInstanceConfig(Organism(organism)).referenceGenome),
            )
        }
    private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
    private var lastPrune = 0L

    /** number of full reloads so far, for tests */
    var fullReloads = 0

    /** makes the next [refresh] reload everything, e.g. after tables were truncated (which fires no triggers) */
    fun forceFullReload() = states.values.forEach { it.loadedAt = 0 }

    fun data(organism: String): OrganismData = states[organism]?.data
        ?: throw LapisException(
            "The query engine has not loaded '$organism' (yet)",
            if (organism in
                states
            ) {
                503
            } else {
                404
            },
        )

    @Synchronized
    @Scheduled(fixedDelayString = "\${loculus.query-engine.refresh-interval-ms:2000}")
    fun refresh() {
        for ((organism, state) in states) {
            if (System.currentTimeMillis() < state.retryAfter) continue
            try {
                val dueForFullReload = state.data == null ||
                    state.loadedOn != LocalDate.now(ZoneOffset.UTC) ||
                    System.currentTimeMillis() - state.loadedAt > fullReloadMinutes * 60_000
                if (dueForFullReload || !applyChanges(organism, state)) fullReload(organism, state)
            } catch (e: Exception) {
                // keeps the data it has; a failed full reload (e.g. a lineage service down) is retried in a minute
                log.error(e) { "Query engine: refreshing $organism failed: $e" }
                state.retryAfter = System.currentTimeMillis() + 60_000
            }
        }
        if (System.currentTimeMillis() - lastPrune > 3_600_000) {
            transaction { exec("delete from released_data_changes where created_at < now() - interval '1 day'") }
            lastPrune = System.currentTimeMillis()
        }
    }

    private fun fullReload(organism: String, state: OrganismState) {
        val started = System.currentTimeMillis()
        val (watermark, rows) = transaction {
            val watermark = currentWatermark()
            val builder = RowBuilder(state.schema)
            watermark to releasedDataModel.getReleasedData(Organism(organism)).map(builder::build).toList()
        }
        state.data = OrganismData(state.schema, rows, System.currentTimeMillis() / 1000, loadLineages(state, rows))
        state.watermark = watermark
        state.loadedAt = started
        state.loadedOn = LocalDate.now(ZoneOffset.UTC)
        fullReloads++
        log.info { "Query engine: loaded ${rows.size} rows of $organism in ${System.currentTimeMillis() - started} ms" }
    }

    /** @return false if the changes need a full reload instead */
    private fun applyChanges(organism: String, state: OrganismState): Boolean = transaction {
        val data = state.data!!
        val watermark = currentWatermark()
        val accessions = mutableSetOf<String>()
        exec(
            "select distinct accession from released_data_changes where organism = ? and xid >= ?::xid8",
            listOf(TextColumnType() to organism, TextColumnType() to state.watermark),
        ) { rs -> while (rs.next()) accessions += rs.getString(1) }
        if (accessions.isEmpty()) {
            state.watermark = watermark
            return@transaction true
        }
        if (accessions.size > MAX_INCREMENTAL_ACCESSIONS) return@transaction false
        val builder = RowBuilder(state.schema)
        val rows = releasedDataModel.getReleasedData(Organism(organism), accessions).map(builder::build).toList()
        val unknownLineage = data.lineages.any { (field, index) ->
            val i = state.schema.index.getValue(field)
            rows.any { row -> (row.values[i] as String?)?.let { index.resolve(it) !in index.definition } == true }
        }
        if (unknownLineage) return@transaction false
        state.data = data.replaceAccessions(accessions, rows, System.currentTimeMillis() / 1000)
        state.watermark = watermark
        log.info { "Query engine: reloaded ${accessions.size} accessions (${rows.size} rows) of $organism" }
        true
    }

    private fun currentWatermark(): String =
        TransactionManager.current().exec("select pg_snapshot_xmin(pg_current_snapshot())::text") { rs ->
            rs.next()
            rs.getString(1)
        }!!

    /** the lineage index of every lineage field, by field name */
    private fun loadLineages(state: OrganismState, rows: List<Row>): Map<String, LineageIndex> {
        val pipelineVersion = state.schema.index["pipelineVersion"]?.let { i ->
            rows.maxOfOrNull {
                it.values[i] as Long?
                    ?: 0
            }
        }
        val definitions = state.config.lineageDefinitions.mapValues { (field, urls) ->
            val url = urls[pipelineVersion.toString()]
                ?: return@mapValues "{}".also {
                    log.warn { "No lineage definitions for $field, pipeline version $pipelineVersion" }
                }
            send(HttpRequest.newBuilder(URI(url)).GET())
        } + state.config.hierarchicalFilters.mapValues { (field, serviceUrl) ->
            val i = state.schema.index.getValue(field)
            val values = rows.mapNotNull { it.values[i] as String? }.toSortedSet()
            val body = objectMapper.writeValueAsString(mapOf("values" to values))
            val url = "${serviceUrl.trimEnd('/')}/silo-lineage"
            send(
                HttpRequest.newBuilder(
                    URI(url),
                ).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)),
            )
                ?: send(
                    HttpRequest.newBuilder(
                        URI("$url?prune=true"),
                    ).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)),
                )
        }

        @Suppress("UNCHECKED_CAST")
        val indices = definitions.mapValues { (_, yaml) ->
            LineageIndex((Yaml().load<Any?>(yaml ?: "{}") as Map<String, Map<String, List<String>>>?).orEmpty())
        }
        return state.schema.fields.filter { it.lineageIndex in indices }.associate {
            it.name to
                indices.getValue(it.lineageIndex!!)
        }
    }

    /** the response body, or null if the response says the request was too large */
    private fun send(request: HttpRequest.Builder): String? {
        val response = httpClient.send(
            request.timeout(Duration.ofSeconds(60)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() == 413) return null
        check(response.statusCode() in 200..299) { "${response.uri()} answered ${response.statusCode()}" }
        return response.body()
    }

    /**
     * The sequences [names] of the kind [kind] (e.g. "unalignedNucleotideSequences") of [rows], in their order.
     * Read from the database in batches, each sequence taken out of the stored data on its own and decompressed.
     */
    fun sequences(organism: String, rows: List<Row>, schema: QuerySchema, kind: String, names: List<String>) =
        rows.asSequence().chunked(SEQUENCE_BATCH).flatMap { batch ->
            val primaryKey = schema.index.getValue("accessionVersion")
            val accessions = batch.map { it.values[schema.index.getValue("accession")] as String }.distinct()
            val text = TextColumnType()
            val byAccessionVersion = HashMap<String, Map<String, String?>>()
            transaction {
                exec(
                    "select accession, version, ${names.joinToString { "processed_data -> ? -> ?" }} " +
                        "from sequence_entries_view where organism = ? and status = 'APPROVED_FOR_RELEASE' " +
                        "and accession in (${accessions.joinToString { "?" }})",
                    names.flatMap { listOf(text to kind, text to it) } + (text to organism) +
                        accessions.map { text to it },
                ) { rs ->
                    while (rs.next()) {
                        byAccessionVersion["${rs.getString(1)}.${rs.getLong(2)}"] =
                            names.withIndex().associate { (i, name) ->
                                name to
                                    rs.getString(3 + i)?.let {
                                        compressionService.decompress(objectMapper.readValue(it))
                                    }
                            }
                    }
                }
            }
            batch.map { it to byAccessionVersion[it.values[primaryKey]].orEmpty() }
        }

    companion object {
        const val MAX_INCREMENTAL_ACCESSIONS = 10_000
        const val SEQUENCE_BATCH = 500
    }
}

package org.loculus.backend.query

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import mu.KotlinLogging
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.model.ReleasedDataModel
import org.loculus.backend.service.submission.CompressionService
import org.loculus.backend.types.Organism
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

private class OrganismState(val config: OrganismQueryConfig, val schema: QuerySchema, objectMapper: ObjectMapper) {
    /** what the projection is computed for: the same in every process (unlike hashCode, which differs for enums) */
    val configHash: String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(
            objectMapper.writeValueAsBytes(
                listOf(
                    schema.fields,
                    schema.referenceGenome.nucleotideSequences,
                    schema.referenceGenome.genes,
                    QueryEngineService.FORMAT,
                ),
            ),
        ),
    )

    @Volatile var data: OrganismData? = null
    var lastSeq = -1L
    var retryAfter = 0L
    var lineagesStale = false
}

/**
 * Keeps the released data of every organism in memory and up to date, in two steps.
 *
 * Projecting, once for all replicas: triggers (migration V1.42) put every accession whose released data may have
 * changed into `released_data_changes`. Whichever replica gets the organism's lock first takes a batch of them, computes
 * their rows (with the same code as get-released-data) and writes them to `query_accessions`, with a new `seq` if they
 * changed. Once a day it puts every accession of the organism into the queue: that catches anything the triggers cannot
 * see, like data use terms that lapse by date. A different config (fields, references) starts the projection again.
 *
 * Following, on every replica: read the accessions with a `seq` above the last one seen and replace their rows. At
 * startup that is all of them. Writers of an organism hold its lock until they commit, so `seq` is in commit order.
 */
@Service
@ConditionalOnProperty("loculus.query-engine.enabled", havingValue = "true")
class QueryEngineService(
    private val releasedDataModel: ReleasedDataModel,
    private val compressionService: CompressionService,
    private val backendConfig: BackendConfig,
    private val objectMapper: ObjectMapper,
    @Value("\${loculus.query-engine.config-path}") configPath: String,
    @Value("\${loculus.query-engine.refresh-interval-ms:1000}") private val refreshIntervalMs: Long,
) {
    private val states: Map<String, OrganismState> =
        objectMapper.readValue<Map<String, OrganismQueryConfig>>(File(configPath)).mapValues { (organism, config) ->
            OrganismState(
                config,
                QuerySchema(config.fields(), backendConfig.getInstanceConfig(Organism(organism)).referenceGenome),
                objectMapper,
            )
        }

    // its own thread: a first load or a slow lineage service must not hold up the backend's other scheduled tasks,
    // which share Spring's single scheduler thread
    private val scheduler =
        Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("query-engine").factory())

    @PostConstruct
    fun start() {
        scheduler.scheduleWithFixedDelay(
            { runCatching { refresh() }.onFailure { log.error(it) { "Query engine: refresh failed: $it" } } },
            0,
            refreshIntervalMs,
            TimeUnit.MILLISECONDS,
        )
    }

    @PreDestroy
    fun stop() {
        scheduler.shutdownNow()
    }

    // HTTP/1.1: the default HTTP/2 upgrade of a plain-http POST is refused by uvicorn (the taxonomy service) with 400
    private val httpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(30)).build()

    /** makes the next [refresh] read everything again, e.g. after tables were truncated (which fires no triggers) */
    fun forceFullReload() = states.values.forEach {
        it.data = null
        it.lastSeq = -1
    }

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
    fun refresh() {
        for ((organism, state) in states) {
            if (System.currentTimeMillis() < state.retryAfter) continue
            try {
                project(organism, state)
                follow(organism, state)
            } catch (e: Exception) {
                // keeps the data it has; retried in a minute (e.g. a lineage service down)
                log.error(e) { "Query engine: refreshing $organism failed: $e" }
                state.retryAfter = System.currentTimeMillis() + 60_000
            }
        }
    }

    private fun project(organism: String, state: OrganismState) = transaction {
        val text = TextColumnType()
        val locked =
            exec(
                "select pg_try_advisory_xact_lock(hashtext('query-projector-' || ?))",
                listOf(text to organism),
            ) { rs ->
                rs.next() && rs.getBoolean(1)
            }
        if (locked != true) return@transaction
        val configHash = state.configHash
        val (storedHash, sweptOn) = exec(
            "select config_hash, swept_on::text from query_state where organism = ?",
            listOf(text to organism),
        ) { rs ->
            if (rs.next()) rs.getString(1) to rs.getString(2) else null to null
        }!!
        // a new config sweeps every accession again, without deleting the projection first: replicas keep serving the
        // rows they have and see each accession's new rows (or none, for one no longer released) as it is projected
        if (storedHash != configHash) {
            exec(
                "insert into query_state values (?, ?, null) on conflict (organism) do update set config_hash = excluded.config_hash, swept_on = null",
                listOf(text to organism, text to configHash),
            )
        }
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        if (storedHash != configHash || sweptOn != today) {
            exec(
                "insert into released_data_changes " +
                    "select organism, accession from sequence_entries where organism = ? and released_at is not null " +
                    "union select organism, accession from query_accessions where organism = ? and rows <> '[]' " +
                    "on conflict do nothing",
                listOf(text to organism, text to organism),
            )
            exec(
                "update query_state set swept_on = ?::date where organism = ?",
                listOf(text to today, text to organism),
            )
        }
        val accessions = mutableListOf<String>()
        exec(
            "delete from released_data_changes where ctid = any(array(select ctid from released_data_changes " +
                "where organism = ? limit $PROJECTOR_BATCH)) returning accession",
            listOf(text to organism),
            explicitStatementType = StatementType.SELECT, // it returns the claimed accessions
        ) { rs -> while (rs.next()) accessions += rs.getString(1) }
        if (accessions.isEmpty()) return@transaction
        val builder = RowBuilder(state.schema)
        val accessionField = state.schema.index.getValue("accession")
        val rows = releasedDataModel.getReleasedData(Organism(organism), accessions).map(builder::build)
            .groupBy { it.values[accessionField] as String }
        val connection = TransactionManager.current().connection.connection as java.sql.Connection
        connection.prepareStatement(
            "insert into query_accessions values (?, ?, nextval('query_seq'), ?::jsonb) " +
                "on conflict (organism, accession) do update set seq = excluded.seq, rows = excluded.rows " +
                "where query_accessions.rows is distinct from excluded.rows",
        ).use { insert ->
            for (accession in accessions) {
                insert.setString(1, organism)
                insert.setString(2, accession)
                insert.setString(
                    3,
                    objectMapper.writeValueAsString(
                        rows[accession].orEmpty().map {
                            it.toJson(state.schema)
                        },
                    ),
                )
                insert.addBatch()
            }
            insert.executeBatch()
        }
        log.info { "Query engine: projected ${accessions.size} accessions of $organism" }
    }

    private fun follow(organism: String, state: OrganismState) {
        val builder = RowBuilder(state.schema)
        val changed = mutableMapOf<String, List<Row>>()
        // only moved on once the changes are in state.data: a failure in between reads them again next time
        var lastSeq = state.lastSeq
        transaction {
            exec(
                "select accession, seq, rows::text from query_accessions where organism = ? and seq > ? order by seq",
                listOf(TextColumnType() to organism, LongColumnType() to state.lastSeq),
            ) { rs ->
                while (rs.next()) {
                    changed[rs.getString(1)] = objectMapper.readTree(rs.getString(3)).map(builder::fromJson)
                    lastSeq = rs.getLong(2)
                }
            }
        }
        val data = state.data
        if (changed.isEmpty() && data != null && !state.lineagesStale) return
        // in seconds, as LAPIS; but always growing, so that two updates within a second differ
        val version = maxOf(System.currentTimeMillis() / 1000, (data?.dataVersion ?: 0) + 1)
        val updated = (data ?: OrganismData(state.schema, emptyList(), version))
            .replaceAccessions(changed.keys, changed.values.flatten(), version)
        val pipelineVersion = { d: OrganismData? ->
            state.schema.index["pipelineVersion"]?.let { i ->
                d?.rows?.maxOfOrNull {
                    it.values[i] as Long?
                        ?: 0
                }
            }
        }
        val unknownLineage = updated.lineages.any { (field, index) ->
            val i = state.schema.index.getValue(field)
            changed.values.flatten().any { row ->
                (row.values[i] as String?)?.let {
                    index.resolve(it) !in
                        index.definition
                } ==
                    true
            }
        }
        val reloadLineages =
            data == null || state.lineagesStale || unknownLineage || pipelineVersion(data) != pipelineVersion(updated)
        state.data = if (reloadLineages) {
            // a lineage service that fails must not hide the data: keep the definitions there are, and try again next time
            val lineages = try {
                loadLineages(state, updated.rows).also { state.lineagesStale = false }
            } catch (e: Exception) {
                log.error(e) { "Query engine: lineage definitions of $organism could not be loaded: $e" }
                state.lineagesStale = true
                updated.lineages
            }
            OrganismData(state.schema, updated.rows, version, lineages)
        } else {
            updated
        }
        state.lastSeq = lastSeq
        log.info { "Query engine: ${changed.size} accessions of $organism changed, ${state.data!!.rows.size} rows" }
    }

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
        const val PROJECTOR_BATCH = 2000
        const val SEQUENCE_BATCH = 500

        /** the version of the stored row format: a change projects everything again */
        const val FORMAT = 1
    }
}

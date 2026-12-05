package org.loculus.backend.query.silo

import com.fasterxml.jackson.databind.ObjectMapper
import org.loculus.backend.query.api.LapisBody
import org.loculus.backend.query.api.LapisInfo
import org.loculus.backend.query.api.LapisQueryExecutor
import org.loculus.backend.query.api.MetadataProjector
import org.loculus.backend.query.api.MutationTables
import org.loculus.backend.query.api.Row
import org.loculus.backend.query.api.Table
import org.loculus.backend.query.api.TableShape
import org.loculus.backend.query.api.validateOrderBy
import org.loculus.backend.query.index.AggregatedRow
import org.loculus.backend.query.index.InsertionRow
import org.loculus.backend.query.index.MutationRow
import org.loculus.backend.query.request.Endpoint
import org.loculus.backend.query.request.QueryRequest
import org.loculus.backend.query.schema.QuerySchema
import org.loculus.backend.query.schema.SequenceType
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** SILO's `POST /query`: SaneQL in, NDJSON rows out. */
class SiloClient(private val baseUrl: String, private val timeout: Duration = Duration.ofSeconds(60)) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    fun query(saneQl: String): List<Map<String, Any?>> {
        val request = HttpRequest.newBuilder(URI.create("${baseUrl.trimEnd('/')}/query"))
            .timeout(timeout)
            .header("Content-Type", "text/plain")
            .header("Accept", "application/x-ndjson")
            .POST(HttpRequest.BodyPublishers.ofString(saneQl))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofLines())
        val lines = response.body().toList()
        if (response.statusCode() != 200) {
            throw SiloException("SILO answered ${response.statusCode()}: ${lines.joinToString("\n").take(500)}")
        }
        @Suppress("UNCHECKED_CAST")
        return lines.filter { it.isNotBlank() }.map { MAPPER.readValue(it, Map::class.java) as Map<String, Any?> }
    }

    private companion object {
        val MAPPER = ObjectMapper()
    }
}

class SiloException(message: String) : RuntimeException(message)

/**
 * Answers a parsed LAPIS request from SILO instead of the in-memory index: renders it with [SiloQuery], then turns
 * SILO's rows into the engine's result types, so ordering, paging, field selection and every output format are the
 * engine's own code. Sequence endpoints are not served (sequences come from Postgres either way).
 */
class SiloBackend(private val client: SiloClient) {
    fun table(schema: QuerySchema, request: QueryRequest): Table {
        val rows = client.query(SiloQuery.render(request, schema))
        return when (request.endpoint) {
            Endpoint.AGGREGATED -> LapisQueryExecutor.aggregated(request, aggregatedRows(schema, request, rows))

            Endpoint.DETAILS -> details(schema, request, rows)

            Endpoint.NUCLEOTIDE_MUTATIONS, Endpoint.AMINO_ACID_MUTATIONS -> {
                val type = sequenceType(request.endpoint)
                MutationTables.mutations(schema, type, mutationRows(schema, rows), request)
            }

            Endpoint.NUCLEOTIDE_INSERTIONS, Endpoint.AMINO_ACID_INSERTIONS -> {
                val type = sequenceType(request.endpoint)
                MutationTables.insertions(schema, type, insertionRows(schema, rows), request)
            }

            else -> error("unreachable: SiloQuery.render rejects ${request.endpoint}")
        }
    }

    fun execute(schema: QuerySchema, request: QueryRequest, info: () -> LapisInfo): LapisBody =
        LapisQueryExecutor.tableBody(table(schema, request), request, info)

    private fun sequenceType(endpoint: Endpoint) = when (endpoint) {
        Endpoint.NUCLEOTIDE_MUTATIONS, Endpoint.NUCLEOTIDE_INSERTIONS -> SequenceType.NUCLEOTIDE
        else -> SequenceType.AMINO_ACID
    }

    private fun typed(schema: QuerySchema, field: String, value: Any?): Any? =
        MetadataProjector.convertText(value?.toString(), schema.field(field)?.type)

    private fun aggregatedRows(schema: QuerySchema, request: QueryRequest, rows: List<Map<String, Any?>>) =
        rows.map { row ->
            AggregatedRow(request.fields.map { typed(schema, it, row[it]) }, (row["count"] as Number).toLong())
        }

    private fun details(schema: QuerySchema, request: QueryRequest, rows: List<Map<String, Any?>>): Table {
        val fields = request.fields.ifEmpty { schema.metadata.map { it.name } }
        validateOrderBy(request.orderBy, fields)
        val table: List<Row> = rows.map { row -> Array(fields.size) { typed(schema, fields[it], row[fields[it]]) } }
        return Table(TableShape(fields), table) // SILO ordered and paged them
    }

    private fun sequenceIndex(schema: QuerySchema, name: Any?) = schema.allSequences().first { it.name == name }.index

    private fun mutationRows(schema: QuerySchema, rows: List<Map<String, Any?>>) = rows.map { row ->
        MutationRow(
            sequenceIndex = sequenceIndex(schema, row["sequenceName"]),
            position = (row["position"] as Number).toInt(),
            symbolFrom = (row["mutationFrom"] as String)[0],
            symbolTo = (row["mutationTo"] as String)[0],
            count = (row["count"] as Number).toLong(),
            coverage = (row["coverage"] as Number).toLong(),
        )
    }

    private fun insertionRows(schema: QuerySchema, rows: List<Map<String, Any?>>) = rows.map { row ->
        InsertionRow(
            sequenceIndex = sequenceIndex(schema, row["sequenceName"]),
            position = (row["position"] as Number).toInt(),
            insertedSymbols = row["insertedSymbols"] as String,
            count = (row["count"] as Number).toLong(),
        )
    }
}

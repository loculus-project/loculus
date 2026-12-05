package org.loculus.backend.query.silo

import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.loculus.backend.query.QueryEngineProperties
import org.loculus.backend.query.QuerySchemaRegistry
import org.loculus.backend.query.api.LapisInfo
import org.loculus.backend.query.api.LapisNotFoundException
import org.loculus.backend.query.api.LapisParams
import org.loculus.backend.query.api.LapisQueryController.Companion.isForm
import org.loculus.backend.query.api.requestId
import org.loculus.backend.query.request.Endpoint
import org.loculus.backend.query.request.LapisRequestParser
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import java.util.concurrent.ConcurrentHashMap

/**
 * The LAPIS routes answered by SILO directly, without LAPIS in between: /{organism}/silo/sample/{route}.
 * The request is parsed as for /{organism}/sample/{route} and rendered by [SiloQuery]; the response has the
 * same format. A prototype for comparing both paths on a preview; on only if `silo-url-template` is set,
 * e.g. `http://loculus-silo-service-%organism%:8081`.
 */
@Hidden
@RestController
@ConditionalOnProperty(prefix = "loculus.query-engine", name = ["silo-url-template"])
class SiloLapisController(private val schemas: QuerySchemaRegistry, properties: QueryEngineProperties) {
    private val urlTemplate = requireNotNull(properties.siloUrlTemplate)
    private val backends = ConcurrentHashMap<String, SiloBackend>()
    private val siloRoutes = listOf(
        Endpoint.AGGREGATED,
        Endpoint.DETAILS,
        Endpoint.NUCLEOTIDE_MUTATIONS,
        Endpoint.AMINO_ACID_MUTATIONS,
        Endpoint.NUCLEOTIDE_INSERTIONS,
        Endpoint.AMINO_ACID_INSERTIONS,
    ).associateBy { it.routeName }

    @RequestMapping(value = ["/{organism}/silo/sample/{route}"], method = [RequestMethod.GET, RequestMethod.POST])
    fun query(
        @PathVariable organism: String,
        @PathVariable route: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val schema = schemas.get(organism) ?: throw LapisNotFoundException("Unknown organism $organism")
        val endpoint = siloRoutes[route] ?: throw LapisNotFoundException("Not served from SILO: $route")
        val isJson = request.method == "POST" && !isForm(request.contentType)
        val params = if (isJson) {
            LapisParams.fromJson(request.inputStream)
        } else {
            LapisParams.fromParameterMap(request.parameterMap)
        }
        val parsed = LapisRequestParser.parse(schema, endpoint, null, params, !isJson)
        val backend = backends.computeIfAbsent(organism) {
            SiloBackend(SiloClient(urlTemplate.replace("%organism%", it)))
        }
        val body = backend.execute(schema, parsed) {
            LapisInfo.create(null, requestId(response), schema.instanceName, request.serverName)
        }
        response.setHeader(HttpHeaders.CONTENT_TYPE, body.contentType)
        body.write(response.outputStream)
    }
}

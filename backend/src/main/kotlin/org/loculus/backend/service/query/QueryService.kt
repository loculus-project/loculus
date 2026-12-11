package org.loculus.backend.service.query

import jakarta.validation.Validator
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.types.QueryParams
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

@Service
class QueryService(
    private val validator: Validator,
    private val backendConfig: BackendConfig,
    private val queryConnector: QueryConnector,
) {
    fun metadata(params: QueryParams): ResponseEntity<StreamingResponseBody> {
        // Validate query parameters
        validateQueryParams(params)

        // Parse q into AST
        if (params.q != null) throw UnprocessableEntityException("q: not supported yet")

        // Return results
        val response = queryConnector.metadata(params)
        return ResponseEntity(response.body, response.headers, HttpStatus.OK)
    }

    private fun validateQueryParams(params: QueryParams) {
        val errors = validator.validate(params)
        if (errors.isNotEmpty()) {
            throw UnprocessableEntityException(
                errors.map { "${it.propertyPath}: ${it.message}" }.sorted().joinToString("; "),
            )
        }

        // Check that sort field is a field that can be queried
        val sort = params.sort ?: return
        val fields = backendConfig.getInstanceConfig(params.organism).schema.queryMetadata.map { it.name }
        if (sort.field !in fields) {
            throw UnprocessableEntityException("sort: Invalid field: ${sort.field}, possible values are: $fields")
        }
    }
}

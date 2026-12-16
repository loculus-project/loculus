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
    private val queryValidator: QueryValidator,
    private val queryConnector: QueryConnector,
) {
    fun metadata(params: QueryParams): ResponseEntity<StreamingResponseBody> {
        // Validate query parameters
        validateQueryParams(params)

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

        // Check that sort and fields arguments only use fields that can be queried
        val queryFields = backendConfig.getInstanceConfig(params.organism).schema.queryMetadata.map { it.name }
        params.sort?.let {
            if (it.field !in queryFields) {
                throw UnprocessableEntityException(
                    "sort: Invalid field: ${it.field}, possible values are: $queryFields",
                )
            }
        }
        val unknownFields = params.fields.orEmpty().filter { it !in queryFields }
        if (unknownFields.isNotEmpty()) {
            throw UnprocessableEntityException(
                "fields: Invalid fields: ${unknownFields.joinToString()}, possible values are: $queryFields",
            )
        }

        // Validate the query node
        if (params.q != null) {
            queryValidator.validate(params.q, backendConfig.getInstanceConfig(params.organism))
        }
    }
}

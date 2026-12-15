package org.loculus.backend.errors

import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.exc.InvalidFormatException
import com.fasterxml.jackson.databind.exc.InvalidNullException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import jakarta.validation.ConstraintViolationException
import mu.KotlinLogging
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler
import java.net.URI

private val log = KotlinLogging.logger {}

@ControllerAdvice
class ExceptionHandler : ResponseEntityExceptionHandler() {

    @ExceptionHandler(Throwable::class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    fun handleUnexpectedException(e: Throwable): ResponseEntity<ProblemDetail> {
        log.error(e) { "Caught unexpected exception: ${e.message}" }

        return responseEntity(
            HttpStatus.INTERNAL_SERVER_ERROR,
            e.message,
        )
    }

    @ExceptionHandler(ConstraintViolationException::class, BadRequestException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun handleBadRequestException(e: Exception): ResponseEntity<ProblemDetail> {
        log.info { "Caught ${e.javaClass}: ${e.message}" }

        return responseEntity(
            HttpStatus.BAD_REQUEST,
            e.message,
        )
    }

    @ExceptionHandler(UnauthorizedException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun handleUnauthorizedException(e: UnauthorizedException): ResponseEntity<ProblemDetail> {
        log.info { "Caught unauthorized exception: ${e.message}" }
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(
                ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, e.message ?: "Unauthorized")
                    .apply {
                        type = URI.create("about:blank")
                    },
            )
    }

    @ExceptionHandler(
        UnprocessableEntityException::class,
        ProcessingValidationException::class,
        DuplicateKeyException::class,
    )
    @ResponseStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    fun handleUnprocessableEntityException(e: Exception): ResponseEntity<ProblemDetail> {
        log.info { "Caught unprocessable entity exception: ${e.message}" }

        return responseEntity(
            HttpStatus.UNPROCESSABLE_CONTENT,
            e.message,
        )
    }

    @ExceptionHandler(ConflictException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun handleConflictException(e: Exception): ResponseEntity<ProblemDetail> {
        log.info { "Caught conflict exception: ${e.message}" }

        return responseEntity(
            HttpStatus.CONFLICT,
            e.message,
        )
    }

    @ExceptionHandler(NotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun handleNotFoundException(e: NotFoundException): ResponseEntity<ProblemDetail> {
        log.info { "Caught not found exception: ${e.message}" }

        return responseEntity(
            HttpStatus.NOT_FOUND,
            e.message,
        )
    }

    @ExceptionHandler(ForbiddenException::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun handleForbiddenException(e: ForbiddenException): ResponseEntity<ProblemDetail> {
        log.info { "Caught forbidden exception: ${e.message}" }

        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(
                ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.message ?: "Forbidden")
                    .apply {
                        type = URI.create("about:blank")
                    },
            )
    }

    @ExceptionHandler(ServiceUnavailableException::class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    fun handleServiceUnavailableException(e: ServiceUnavailableException): ResponseEntity<ProblemDetail> {
        log.info { "Caught service unavailable exception: ${e.message}" }

        return responseEntity(
            HttpStatus.SERVICE_UNAVAILABLE,
            e.message,
        )
    }

    private fun responseEntity(httpStatus: HttpStatus, detail: String?): ResponseEntity<ProblemDetail> =
        responseEntity(httpStatus, httpStatus.reasonPhrase, detail)

    private fun responseEntity(
        httpStatus: HttpStatusCode,
        title: String,
        detail: String?,
    ): ResponseEntity<ProblemDetail> = ResponseEntity
        .status(httpStatus)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            ProblemDetail.forStatus(httpStatus).also {
                it.title = title
                it.detail = detail
            },
        )

    override fun createProblemDetail(
        ex: java.lang.Exception,
        status: HttpStatusCode,
        defaultDetail: String,
        detailMessageCode: String?,
        detailMessageArguments: Array<out Any>?,
        request: WebRequest,
    ): ProblemDetail {
        log.warn { "Caught ${ex.javaClass}: ${ex.message}" }

        return super.createProblemDetail(ex, status, defaultDetail, detailMessageCode, detailMessageArguments, request)
    }

    override fun handleHttpMessageNotReadable(
        ex: HttpMessageNotReadableException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val detail = when (val cause = ex.cause) {
            null -> "Required request body is missing."
            is InvalidNullException -> "JSON parse error: `${cause.fieldPath()}` is required and must not be null."
            is MismatchedInputException ->
                cause.problem()?.let { "JSON parse error: `${cause.fieldPath()}` $it." } ?: ex.message
            else -> ex.message
        } ?: "Failed to read request"
        val body = createProblemDetail(ex, status, detail, null, null, request)
        return handleExceptionInternal(ex, body, headers, status, request)
    }

    private fun MismatchedInputException.fieldPath() = path
        .joinToString("") { it.fieldName?.let { name -> ".$name" } ?: "[${it.index}]" }
        .removePrefix(".")
        .ifEmpty { "request body" }

    private fun MismatchedInputException.problem(): String? {
        val type: Class<*> = targetType ?: return null
        val expected = type.enumConstants?.let { "one of ${it.contentToString()}" } ?: "of type ${type.simpleName}"
        return when (currentToken) {
            JsonToken.END_OBJECT -> "is required"
            JsonToken.VALUE_NULL -> "must not be null"
            else -> "must be $expected, got ${if (this is InvalidFormatException) "\"$value\"" else currentToken}"
        }
    }
}

class BadRequestException(message: String, override val cause: Throwable? = null) : RuntimeException(message)
class UnauthorizedException(message: String) : RuntimeException(message)
class ForbiddenException(message: String) : RuntimeException(message)
class UnprocessableEntityException(message: String) : RuntimeException(message)
class NotFoundException(message: String) : RuntimeException(message)
class ProcessingValidationException(message: String) : RuntimeException(message)
class DuplicateKeyException(message: String) : RuntimeException(message)
class ConflictException(message: String) : RuntimeException(message)
class ServiceUnavailableException(message: String) : RuntimeException(message)

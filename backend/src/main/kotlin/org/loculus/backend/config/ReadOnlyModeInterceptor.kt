package org.loculus.backend.config

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.loculus.backend.errors.ServiceUnavailableException
import org.loculus.backend.query.LapisController
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor

class ReadOnlyModeInterceptor(private val backendConfig: BackendConfig) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        // the query engine's LAPIS endpoints take queries as POST bodies, but only read
        val isQuery = handler is HandlerMethod && handler.beanType == LapisController::class.java
        if (backendConfig.readOnlyMode && isWriteMethod(request.method) && !isQuery) {
            throw ServiceUnavailableException(
                "This Loculus instance is in read-only mode; write requests are disabled.",
            )
        }
        return true
    }

    private fun isWriteMethod(method: String): Boolean = method in WRITE_METHODS

    companion object {
        private val WRITE_METHODS = setOf("POST", "PUT", "DELETE", "PATCH")
    }
}

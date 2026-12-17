package org.loculus.backend.service.submission

import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.`is`
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.types.AccessionVersion
import java.net.InetAddress
import java.net.InetSocketAddress

class EnaSuppressedListServiceTest {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val backendConfig = mockk<BackendConfig>()
    private val service = EnaSuppressedListService(backendConfig)

    @AfterEach
    fun stopServer() = server.stop(0)

    @Test
    fun `GIVEN no url THEN returns an empty list`() {
        every { backendConfig.enaSuppressedListUrl } returns null

        assertThat(service.getSuppressedAccessionVersions(), `is`(empty()))
    }

    @Test
    fun `GIVEN a list THEN returns its accession versions`() {
        serve(200, "LOC_0001.1\r\n\nLOC_0002.12 \n")

        assertThat(
            service.getSuppressedAccessionVersions(),
            `is`(listOf(AccessionVersion("LOC_0001", 1), AccessionVersion("LOC_0002", 12))),
        )
    }

    @Test
    fun `GIVEN the list is not available THEN throws`() {
        serve(404, "not found")

        assertThrows<IllegalStateException> { service.getSuppressedAccessionVersions() }
    }

    private fun serve(status: Int, body: String) {
        server.createContext("/") {
            it.sendResponseHeaders(status, body.length.toLong())
            it.responseBody.use { stream -> stream.write(body.toByteArray()) }
        }
        server.start()
        every { backendConfig.enaSuppressedListUrl } returns "http://127.0.0.1:${server.address.port}/list.txt"
    }
}

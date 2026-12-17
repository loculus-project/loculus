package org.loculus.backend.service.submission

import org.loculus.backend.config.BackendConfig
import org.loculus.backend.types.AccessionVersion
import org.springframework.stereotype.Service
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Service
class EnaSuppressedListService(private val backendConfig: BackendConfig) {
    private val httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()

    /**
     * Returns the accession versions that must not be deposited to ENA.
     * The ena-deposition pod uses the same list, a text file with one accession version per line.
     * Throws if the list can't be retrieved, so that suppressed entries are never listed as candidates.
     */
    fun getSuppressedAccessionVersions(): List<AccessionVersion> {
        val url = backendConfig.enaSuppressedListUrl ?: return emptyList()
        val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) {
            "Failed to retrieve list of suppressed sequences from $url: status ${response.statusCode()}"
        }
        return response.body().lines().map { it.trim() }.filter { it.isNotEmpty() }
            .map(AccessionVersion::fromString)
    }
}

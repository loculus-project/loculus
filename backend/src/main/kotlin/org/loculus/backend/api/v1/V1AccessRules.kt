package org.loculus.backend.api.v1

import org.loculus.backend.auth.Roles.SUPER_USER
import org.loculus.backend.config.V1_API_VERSION
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer

private val getEndpointsThatArePublic = arrayOf(
    // Enables 'GET /$V1_API_VERSION/groups/{groupId}' endpoint to be public
    "/$V1_API_VERSION/groups/*",
    "/$V1_API_VERSION/seqsets/*",
    "/$V1_API_VERSION/seqsets/*/records",
    "/$V1_API_VERSION/seqsets/*/citations",
    "/$V1_API_VERSION/seqsets/*/versions",
    "/$V1_API_VERSION/seqsets/*/author",
    "/$V1_API_VERSION/seq/*/citations",
)

private val adminEndpoints = arrayOf(
    "/$V1_API_VERSION/admin/**",
)

fun v1AccessRules(auth: AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry) {
    auth.requestMatchers(HttpMethod.GET, *getEndpointsThatArePublic).permitAll()
    auth.requestMatchers(*adminEndpoints).hasAuthority(SUPER_USER)
}

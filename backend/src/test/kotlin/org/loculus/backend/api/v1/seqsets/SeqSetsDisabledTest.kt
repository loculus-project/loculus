package org.loculus.backend.api.v1.seqsets

import org.junit.jupiter.api.Test
import org.loculus.backend.config.BackendSpringProperty
import org.loculus.backend.testutil.EndpointTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@EndpointTest(
    properties = ["${BackendSpringProperty.ENABLE_SEQSETS}=false"],
)
@Import(SeqSetsControllerClient::class)
class SeqSetsDisabledTest(@Autowired private val client: SeqSetsControllerClient) {
    @Test
    fun `GIVEN SeqSets are disabled WHEN getting my SeqSets THEN returns 404`() {
        client.getUserSeqSets()
            .andExpect(status().isNotFound)
    }

    @Test
    fun `GIVEN SeqSets are disabled WHEN creating a SeqSet THEN returns 404`() {
        client.createSeqSet()
            .andExpect(status().isNotFound)
    }
}

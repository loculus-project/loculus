package org.loculus.backend.service.seqsetcitations

import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.mockk
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.MatcherAssert.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.springframework.beans.factory.annotation.Autowired

private const val SEQSET_NAME = "seqSet name"

@EndpointTest
class SeqSetCitationsDatabaseServiceTest(@Autowired private val service: SeqSetCitationsDatabaseService) {
    @MockkBean
    lateinit var accessionPreconditionValidator: AccessionPreconditionValidator

    @BeforeEach
    fun setup() {
        every { accessionPreconditionValidator.validate(any()) } returns Unit
    }

    @Test
    fun `WHEN creating a seqSet with a name and description of 255 characters THEN the seqSet is created`() {
        val seqSet = service.createSeqSet(user, "a".repeat(255), records, "a".repeat(255))

        assertEquals(1, seqSet.seqSetVersion)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tooLongFieldTestCases")
    fun `WHEN creating a seqSet with a field longer than 255 characters THEN it is rejected`(
        field: String,
        name: String,
        description: String?,
    ) {
        val exception = assertThrows<UnprocessableEntityException> {
            service.createSeqSet(user, name, records, description)
        }
        assertThat(exception.message, containsString(field))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tooLongFieldTestCases")
    fun `WHEN updating a seqSet with a field longer than 255 characters THEN it is rejected`(
        field: String,
        name: String,
        description: String?,
    ) {
        val seqSetId = service.createSeqSet(user, SEQSET_NAME, records, null).seqSetId

        val exception = assertThrows<UnprocessableEntityException> {
            service.updateSeqSet(user, seqSetId, name, records, description)
        }
        assertThat(exception.message, containsString(field))
    }

    companion object {
        private val user = authenticatedUser(DEFAULT_USER_NAME)
        private val records = listOf(SubmittedSeqSetRecord("mock-sequence-accession.1"))

        private fun authenticatedUser(username: String) = mockk<AuthenticatedUser>().also {
            every { it.username } returns username
        }

        private val tooLong = "a".repeat(256)

        @JvmStatic
        fun tooLongFieldTestCases(): List<Arguments> = listOf(
            Arguments.of("name", tooLong, null),
            Arguments.of("description", SEQSET_NAME, tooLong),
        )
    }
}

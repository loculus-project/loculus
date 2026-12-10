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
import org.loculus.backend.errors.ForbiddenException
import org.loculus.backend.errors.NotFoundException
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.ALTERNATIVE_DEFAULT_USER_NAME
import org.loculus.backend.testutil.DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.springframework.beans.factory.annotation.Autowired

private const val NON_EXISTENT_SEQSET_ID = "nonExistentSeqSet"
private const val SEQSET_NAME = "seqSet name"

@EndpointTest
class SeqSetCitationsDatabaseServiceTest(@Autowired private val service: SeqSetCitationsDatabaseService) {
    @MockkBean
    lateinit var accessionPreconditionValidator: AccessionPreconditionValidator

    @MockkBean
    lateinit var crossRefService: CrossRefService

    @BeforeEach
    fun setup() {
        every { accessionPreconditionValidator.validate(any()) } returns Unit
        every { crossRefService.doiPrefix } returns "10.1234"
        every { crossRefService.isActive } returns true
        every { crossRefService.isWriteEnabled } returns true
        every { crossRefService.generateCrossRefXML(any()) } returns "<doi_batch/>"
        every { crossRefService.postCrossRefXML(any()) } returns "Crossref API response"
    }

    @Test
    fun `WHEN creating a seqSet with a name and description of 255 characters THEN the seqSet is created`() {
        val seqSet = service.createSeqSet(user, SubmittedSeqSet("a".repeat(255), "a".repeat(255), records))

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
            service.createSeqSet(user, SubmittedSeqSet(name, description, records))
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
        val seqSetId = service.createSeqSet(user, SubmittedSeqSet(SEQSET_NAME, null, records)).seqSetId

        val exception = assertThrows<UnprocessableEntityException> {
            service.updateSeqSet(user, seqSetId, SubmittedSeqSet(name, description, records))
        }
        assertThat(exception.message, containsString(field))
    }

    @ParameterizedTest
    @MethodSource("functionsRequiringCreator")
    fun `GIVEN a seqSet WHEN another user calls a function requiring the creator THEN it is forbidden`(
        scenario: Scenario,
    ) {
        val seqSetId = service.createSeqSet(user, SubmittedSeqSet(SEQSET_NAME, null, records)).seqSetId

        val exception = assertThrows<ForbiddenException> { scenario.call(service, seqSetId, otherUser) }
        assertEquals(
            "User $ALTERNATIVE_DEFAULT_USER_NAME is not the creator of SeqSet $seqSetId. Action not allowed.",
            exception.message,
        )
    }

    @ParameterizedTest
    @MethodSource("functionsRequiringCreator")
    fun `WHEN the seqSet does not exist THEN it is not found`(scenario: Scenario) {
        assertThrows<NotFoundException> { scenario.call(service, NON_EXISTENT_SEQSET_ID, user) }
    }

    @Test
    fun `GIVEN a seqSet version with a DOI WHEN creating a DOI for it again THEN it is rejected`() {
        val seqSetId = service.createSeqSet(user, SubmittedSeqSet(SEQSET_NAME, null, records)).seqSetId
        service.createSeqSetDOI(user, seqSetId, 1)

        val exception = assertThrows<UnprocessableEntityException> { service.createSeqSetDOI(user, seqSetId, 1) }
        assertEquals("SeqSet $seqSetId, version 1 already has a DOI", exception.message)
    }

    companion object {
        private val user = authenticatedUser(DEFAULT_USER_NAME)
        private val otherUser = authenticatedUser(ALTERNATIVE_DEFAULT_USER_NAME)
        private val records = listOf(SubmittedSeqSetRecord("mock-sequence-accession.1"))

        private fun authenticatedUser(username: String) = mockk<AuthenticatedUser>().also {
            every { it.username } returns username
        }

        data class Scenario(
            val name: String,
            val call: (service: SeqSetCitationsDatabaseService, seqSetId: String, user: AuthenticatedUser) -> Unit,
        ) {
            override fun toString() = name
        }

        @JvmStatic
        fun functionsRequiringCreator(): List<Scenario> = listOf(
            Scenario("updateSeqSet") { service, seqSetId, user ->
                service.updateSeqSet(user, seqSetId, SubmittedSeqSet("new name", null, records))
            },
            Scenario("createSeqSetDOI") { service, seqSetId, user -> service.createSeqSetDOI(user, seqSetId, 1) },
            Scenario("deleteSeqSet") { service, seqSetId, user -> service.deleteSeqSet(user, seqSetId, 1) },
        )

        private val tooLong = "a".repeat(256)

        @JvmStatic
        fun tooLongFieldTestCases(): List<Arguments> = listOf(
            Arguments.of("name", tooLong, null),
            Arguments.of("description", SEQSET_NAME, tooLong),
        )
    }
}

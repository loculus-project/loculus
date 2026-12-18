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
import org.keycloak.representations.idm.UserRepresentation
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.errors.ForbiddenException
import org.loculus.backend.errors.NotFoundException
import org.loculus.backend.errors.ServiceUnavailableException
import org.loculus.backend.errors.TooManyRequestsException
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.service.KeycloakAdapter
import org.loculus.backend.service.crossref.CrossRefService
import org.loculus.backend.service.submission.AccessionPreconditionValidator
import org.loculus.backend.testutil.ALTERNATIVE_DEFAULT_USER_NAME
import org.loculus.backend.testutil.DEFAULT_USER_NAME
import org.loculus.backend.testutil.EndpointTest
import org.loculus.backend.types.AddSeqSetCitationRequest
import org.loculus.backend.types.AdminSeqSetCitation
import org.loculus.backend.types.AuthorProfile
import org.loculus.backend.types.CitationContributor
import org.loculus.backend.types.CitationOrigin
import org.loculus.backend.types.CitationSource
import org.loculus.backend.types.SeqSet
import org.loculus.backend.types.SeqSetCitationSource
import org.loculus.backend.types.SeqSetCitationsConstants
import org.loculus.backend.types.SeqSetCitingSequence
import org.loculus.backend.types.SeqSetRecord
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.springframework.beans.factory.annotation.Autowired

private const val NON_EXISTENT_SEQSET_ID = "nonExistentSeqSet"
private const val NON_EXISTENT_USER_NAME = "nonExistentUser"
private const val SEQSET_NAME = "seqSet name"
private const val SEQSET_DESCRIPTION = "seqSet description"
private const val ACCESSION = "mock-sequence-accession"
private const val DOI_PREFIX = "10.1234"

@EndpointTest
class SeqSetCitationsDatabaseServiceTest(@Autowired private val service: SeqSetCitationsDatabaseService) {
    @MockkBean
    lateinit var accessionPreconditionValidator: AccessionPreconditionValidator

    @MockkBean
    lateinit var crossRefService: CrossRefService

    @MockkBean
    lateinit var keycloakAdapter: KeycloakAdapter

    @BeforeEach
    fun setup() {
        every { accessionPreconditionValidator.validate(any()) } returns Unit
        every { crossRefService.doiPrefix } returns DOI_PREFIX
        every { crossRefService.isActive } returns true
        every { crossRefService.isWriteEnabled } returns true
        every { crossRefService.generateCrossRefXML(any()) } returns "<doi_batch/>"
        every { crossRefService.postCrossRefXML(any()) } returns "Crossref API response"
        every { keycloakAdapter.getUsersWithName(any()) } answers {
            listOf(
                UserRepresentation().apply {
                    username = firstArg()
                    email = "${firstArg<String>()}@example.com"
                    firstName = "Test"
                    lastName = "User"
                    attributes = mapOf("university" to listOf("Test University"))
                },
            )
        }
        every { keycloakAdapter.getUsersWithName(NON_EXISTENT_USER_NAME) } returns emptyList()
    }

    @Test
    fun `WHEN creating a seqSet THEN the first version is returned`() {
        val created = service.createSeqSet(user, seqSet)

        assertEquals(
            SeqSet(
                seqSetId = created.seqSetId,
                seqSetVersion = 1,
                name = SEQSET_NAME,
                createdAt = created.createdAt,
                createdBy = DEFAULT_USER_NAME,
                description = SEQSET_DESCRIPTION,
                seqSetDOI = null,
            ),
            created,
        )
        assertEquals(created, service.getSeqSet(created.seqSetId))
    }

    @Test
    fun `WHEN creating a seqSet with a name and description of 255 characters THEN the seqSet is created`() {
        val created = service.createSeqSet(user, seqSet.copy(name = "a".repeat(255), description = "a".repeat(255)))

        assertEquals(1, created.seqSetVersion)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidFieldTestCases")
    fun `WHEN creating a seqSet with an invalid field THEN it is rejected`(
        violation: String,
        invalidSeqSet: SubmittedSeqSet,
    ) {
        val exception = assertThrows<UnprocessableEntityException> { service.createSeqSet(user, invalidSeqSet) }
        assertEquals(violation, exception.message)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidFieldTestCases")
    fun `GIVEN a seqSet WHEN updating it with an invalid field THEN it is rejected`(
        violation: String,
        invalidSeqSet: SubmittedSeqSet,
    ) {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<UnprocessableEntityException> {
            service.updateSeqSet(user, seqSetId, invalidSeqSet)
        }
        assertEquals(violation, exception.message)
    }

    @Test
    fun `WHEN validating no records THEN they are rejected`() {
        val exception = assertThrows<UnprocessableEntityException> { service.validateSeqSetRecords(emptyList()) }

        assertThat(exception.message, containsString("No accessions provided"))
    }

    @Test
    fun `WHEN validating records with duplicate accessions THEN they are rejected`() {
        val exception = assertThrows<UnprocessableEntityException> {
            service.validateSeqSetRecords(records("$ACCESSION.1", "$ACCESSION.2", "$ACCESSION.1"))
        }

        assertEquals(
            "SeqSet must not contain duplicate accessions. " +
                "The following accessions appear at least twice: $ACCESSION.1",
            exception.message,
        )
    }

    @Test
    fun `GIVEN a seqSet with two versions WHEN getting it THEN the requested or the latest version is returned`() {
        val firstVersion = service.createSeqSet(user, seqSet)
        val secondVersion = service.updateSeqSet(user, firstVersion.seqSetId, changedSeqSet)

        assertEquals(firstVersion, service.getSeqSet(firstVersion.seqSetId, 1))
        assertEquals(secondVersion, service.getSeqSet(firstVersion.seqSetId, 2))
        assertEquals(secondVersion, service.getSeqSet(firstVersion.seqSetId))
    }

    @Test
    fun `GIVEN a seqSet with two versions WHEN getting its versions THEN they are returned in ascending order`() {
        val firstVersion = service.createSeqSet(user, seqSet)
        val secondVersion = service.updateSeqSet(user, firstVersion.seqSetId, changedSeqSet)

        assertEquals(listOf(firstVersion, secondVersion), service.getSeqSetVersions(firstVersion.seqSetId))
    }

    @ParameterizedTest
    @MethodSource("functionsWithSeqSetId")
    fun `WHEN the seqSet does not exist THEN it is not found`(scenario: Scenario) {
        assertThrows<NotFoundException> { scenario.call(service, NON_EXISTENT_SEQSET_ID, user) }
    }

    @Test
    fun `GIVEN a seqSet WHEN getting a version that does not exist THEN it is not found`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<NotFoundException> { service.getSeqSet(seqSetId, 2) }
        assertEquals("SeqSet $seqSetId, version 2 does not exist", exception.message)
    }

    @Test
    fun `WHEN getting seqSet records THEN focal records come first, then by accession ascending`() {
        val seqSetId = service.createSeqSet(
            user,
            seqSet.copy(
                records = listOf(
                    SubmittedSeqSetRecord("ACC_D.1", isFocal = false),
                    SubmittedSeqSetRecord("ACC_C.1", isFocal = true),
                    SubmittedSeqSetRecord("ACC_B.1", isFocal = false),
                    SubmittedSeqSetRecord("ACC_A.1", isFocal = true),
                ),
            ),
        ).seqSetId

        assertEquals(
            listOf(
                SeqSetRecord("ACC_A.1", isFocal = true),
                SeqSetRecord("ACC_C.1", isFocal = true),
                SeqSetRecord("ACC_B.1", isFocal = false),
                SeqSetRecord("ACC_D.1", isFocal = false),
            ),
            service.getSeqSetRecords(seqSetId, 1),
        )
    }

    @Test
    fun `WHEN creating a seqSet with versioned and unversioned records THEN they are returned as submitted`() {
        val seqSetId = service.createSeqSet(
            user,
            seqSet.copy(
                records = listOf(
                    SubmittedSeqSetRecord(ACCESSION, isFocal = true),
                    SubmittedSeqSetRecord("$ACCESSION-other.2", isFocal = false),
                ),
            ),
        ).seqSetId

        assertEquals(
            listOf(SeqSetRecord(ACCESSION, isFocal = true), SeqSetRecord("$ACCESSION-other.2", isFocal = false)),
            service.getSeqSetRecords(seqSetId, 1),
        )
    }

    @Test
    fun `GIVEN a seqSet with two versions WHEN getting records without a version THEN the latest are returned`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId
        service.updateSeqSet(user, seqSetId, seqSet.copy(records = records("$ACCESSION-other.2")))

        assertEquals(listOf(SeqSetRecord("$ACCESSION-other.2")), service.getSeqSetRecords(seqSetId))
    }

    @Test
    fun `GIVEN a seqSet WHEN its creator updates it THEN a new version is returned and the old one is kept`() {
        val firstVersion = service.createSeqSet(user, seqSet)

        val secondVersion = service.updateSeqSet(user, firstVersion.seqSetId, changedSeqSet)

        assertEquals(
            firstVersion.copy(
                seqSetVersion = 2,
                name = changedSeqSet.name,
                description = changedSeqSet.description,
                createdAt = secondVersion.createdAt,
            ),
            secondVersion,
        )
        assertEquals(firstVersion, service.getSeqSet(firstVersion.seqSetId, 1))
    }

    @Test
    fun `GIVEN the same accession in two seqSets WHEN updating one of them THEN both keep their records`() {
        val sharedRecords = records("ACC_SHARED.1")
        val firstSeqSetId = service.createSeqSet(user, seqSet.copy(records = sharedRecords)).seqSetId
        val secondSeqSetId = service.createSeqSet(user, seqSet.copy(records = sharedRecords)).seqSetId

        service.updateSeqSet(
            user,
            firstSeqSetId,
            seqSet.copy(records = sharedRecords + SubmittedSeqSetRecord("ACC_OTHER.1", isFocal = false)),
        )

        assertEquals(
            listOf(SeqSetRecord("ACC_SHARED.1"), SeqSetRecord("ACC_OTHER.1", isFocal = false)),
            service.getSeqSetRecords(firstSeqSetId, 2),
        )
        assertEquals(listOf(SeqSetRecord("ACC_SHARED.1")), service.getSeqSetRecords(firstSeqSetId, 1))
        assertEquals(listOf(SeqSetRecord("ACC_SHARED.1")), service.getSeqSetRecords(secondSeqSetId, 1))
    }

    @Test
    fun `GIVEN a seqSet WHEN updating it without changes THEN it is rejected`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<UnprocessableEntityException> { service.updateSeqSet(user, seqSetId, seqSet) }
        assertEquals("SeqSet update must contain at least one change", exception.message)
    }

    @Test
    fun `GIVEN a seqSet WHEN updating it with the same records in a different order THEN it is rejected`() {
        val focal = SubmittedSeqSetRecord("$ACCESSION.1", isFocal = true)
        val background = SubmittedSeqSetRecord("$ACCESSION.2", isFocal = false)
        val seqSetId = service.createSeqSet(user, seqSet.copy(records = listOf(focal, background))).seqSetId

        val exception = assertThrows<UnprocessableEntityException> {
            service.updateSeqSet(user, seqSetId, seqSet.copy(records = listOf(background, focal)))
        }
        assertEquals("SeqSet update must contain at least one change", exception.message)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singleChangeTestCases")
    fun `GIVEN a seqSet WHEN updating it with a single change THEN a new version is created`(
        change: String,
        changedSeqSet: SubmittedSeqSet,
    ) {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        assertEquals(2, service.updateSeqSet(user, seqSetId, changedSeqSet).seqSetVersion)
    }

    @ParameterizedTest
    @MethodSource("functionsRequiringCreator")
    fun `GIVEN a seqSet WHEN another user calls a function requiring the creator THEN it is forbidden`(
        scenario: Scenario,
    ) {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<ForbiddenException> { scenario.call(service, seqSetId, otherUser) }
        assertEquals(
            "User $ALTERNATIVE_DEFAULT_USER_NAME is not the creator of SeqSet $seqSetId. Action not allowed.",
            exception.message,
        )
    }

    @Test
    fun `GIVEN seqSets of two users WHEN getting the seqSets of a user THEN their latest versions are returned`() {
        val firstSeqSet = service.createSeqSet(user, seqSet)
        val secondSeqSet = service.createSeqSet(user, seqSet)
        val updatedFirstSeqSet = service.updateSeqSet(user, firstSeqSet.seqSetId, changedSeqSet)
        service.createSeqSet(otherUser, seqSet)

        assertEquals(listOf(updatedFirstSeqSet, secondSeqSet), service.getSeqSetsOfUser(user))
    }

    @Test
    fun `GIVEN seqSets of two users WHEN getting the seqSets of a user with previous versions THEN all are returned`() {
        val firstSeqSet = service.createSeqSet(user, seqSet)
        val secondSeqSet = service.createSeqSet(user, seqSet)
        val updatedFirstSeqSet = service.updateSeqSet(user, firstSeqSet.seqSetId, changedSeqSet)
        service.createSeqSet(otherUser, seqSet)

        assertEquals(
            listOf(firstSeqSet, secondSeqSet, updatedFirstSeqSet),
            service.getSeqSetsOfUser(user, includePreviousVersions = true),
        )
    }

    @Test
    fun `GIVEN a seqSet with two versions WHEN deleting one version THEN only the other one is left`() {
        val firstVersion = service.createSeqSet(user, seqSet)
        service.updateSeqSet(user, firstVersion.seqSetId, changedSeqSet)

        service.deleteSeqSet(user, firstVersion.seqSetId, 2)

        assertEquals(listOf(firstVersion), service.getSeqSetVersions(firstVersion.seqSetId))
    }

    @Test
    fun `GIVEN a seqSet version with a DOI WHEN deleting it THEN it is rejected`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId
        service.createSeqSetDOI(user, seqSetId, 1)

        val exception = assertThrows<UnprocessableEntityException> { service.deleteSeqSet(user, seqSetId, 1) }
        assertEquals("SeqSet $seqSetId, version 1 has a DOI and cannot be deleted", exception.message)
    }

    @Test
    fun `GIVEN a seqSet WHEN creating a DOI for it THEN the seqSet is returned with the DOI`() {
        val created = service.createSeqSet(user, seqSet)

        val withDOI = service.createSeqSetDOI(user, created.seqSetId, 1)

        assertEquals(created.copy(seqSetDOI = "$DOI_PREFIX/${created.seqSetId}.1"), withDOI)
        assertEquals(withDOI, service.getSeqSet(created.seqSetId, 1))
    }

    @Test
    fun `GIVEN a seqSet version with a DOI WHEN creating a DOI for it again THEN it is rejected`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId
        service.createSeqSetDOI(user, seqSetId, 1)

        val exception = assertThrows<UnprocessableEntityException> { service.createSeqSetDOI(user, seqSetId, 1) }
        assertEquals("SeqSet $seqSetId, version 1 already has a DOI", exception.message)
    }

    @Test
    fun `GIVEN crossref is not active WHEN creating a DOI THEN the service is unavailable`() {
        every { crossRefService.isActive } returns false
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<ServiceUnavailableException> { service.createSeqSetDOI(user, seqSetId, 1) }
        assertThat(exception.message, containsString("not active"))
    }

    @Test
    fun `GIVEN crossref is not write-enabled WHEN creating a DOI THEN the service is unavailable`() {
        every { crossRefService.isWriteEnabled } returns false
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<ServiceUnavailableException> { service.createSeqSetDOI(user, seqSetId, 1) }
        assertThat(exception.message, containsString("not write-enabled"))
    }

    @Test
    fun `GIVEN a user at the weekly DOI limit WHEN creating another DOI THEN it is rejected`() {
        repeat(SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT) { createSeqSetWithDOI() }
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        val exception = assertThrows<TooManyRequestsException> { service.createSeqSetDOI(user, seqSetId, 1) }
        assertEquals(
            "User exceeded limit of ${SeqSetCitationsConstants.DOI_WEEKLY_RATE_LIMIT} DOIs created per week.",
            exception.message,
        )
    }

    @Test
    fun `GIVEN a seqSet without citations WHEN getting its citations THEN there are none`() {
        val seqSetId = service.createSeqSet(user, seqSet).seqSetId

        assertEquals(emptyList<CitationSource>(), service.getSeqSetCitations(seqSetId, 1))
    }

    @Test
    fun `GIVEN a cited seqSet version WHEN getting citations THEN they belong to the requested or latest version`() {
        val cited = createSeqSetWithDOI()
        service.updateSeqSet(user, cited.seqSetId, changedSeqSet)
        addCrossRefCitation(citationSource, cited)

        assertEquals(listOf(citationSource), service.getSeqSetCitations(cited.seqSetId, 1))
        assertEquals(emptyList<CitationSource>(), service.getSeqSetCitations(cited.seqSetId, 2))
        assertEquals(emptyList<CitationSource>(), service.getSeqSetCitations(cited.seqSetId))
    }

    @Test
    fun `WHEN several crossref updates link the same citation source THEN all citations are recorded`() {
        val firstSeqSet = createSeqSetWithDOI()
        val secondSeqSet = createSeqSetWithDOI()

        addCrossRefCitation(citationSource, firstSeqSet)
        addCrossRefCitation(citationSource, firstSeqSet, secondSeqSet)

        assertEquals(listOf(citationSource), service.getSeqSetCitations(firstSeqSet.seqSetId, 1))
        assertEquals(listOf(citationSource), service.getSeqSetCitations(secondSeqSet.seqSetId, 1))
    }

    @Test
    fun `GIVEN a cited seqSet WHEN getting citations of one of its sequences THEN the citing seqSet is returned`() {
        val cited = createSeqSetWithDOI(records("$ACCESSION.1"))
        addCrossRefCitation(citationSource, cited)

        val citation = service.getSequenceCitations(ACCESSION).single()

        assertEquals(citationSource, citation.source)
        assertEquals(listOf(SeqSetCitingSequence(cited.seqSetId, 1, "$ACCESSION.1")), citation.seqSets)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sequenceCitationVersionCases")
    fun `GIVEN seqSets citing different versions of an accession WHEN getting sequence citations`(
        case: SequenceCitationVersionCase,
    ) {
        listOf(ACCESSION, "$ACCESSION.1", "$ACCESSION.2", "$ACCESSION-other.1").forEach { accession ->
            addCrossRefCitation(
                citationSource.copy(sourceDOI = "paper-citing-$accession"),
                createSeqSetWithDOI(records(accession)),
            )
        }

        assertEquals(
            case.expectedCitingSourceDOIs,
            service.getSequenceCitations(case.accession, case.version).map { it.source.sourceDOI }.toSet(),
        )
    }

    @Test
    fun `GIVEN no citations WHEN getting all seqSet citations THEN there are none`() {
        service.createSeqSet(user, seqSet)

        assertEquals(emptyList<AdminSeqSetCitation>(), service.getAllSeqSetCitations())
    }

    @Test
    fun `GIVEN a cited seqSet WHEN getting all seqSet citations THEN the citation is returned with the seqSet`() {
        val cited = createSeqSetWithDOI()
        addCrossRefCitation(citationSource, cited)

        assertEquals(
            listOf(AdminSeqSetCitation(citationSource, listOf(cited), CitationOrigin.CROSSREF)),
            service.getAllSeqSetCitations(),
        )
    }

    @Test
    fun `GIVEN a seqSet WHEN adding a curated citation for it THEN the citation is recorded as curated`() {
        val cited = service.createSeqSet(user, seqSet)
        val expectedCitation = AdminSeqSetCitation(citationSource, listOf(cited), CitationOrigin.CURATED)

        assertEquals(expectedCitation, service.addCuratedCitation(curatedCitation(citationSource, cited)))
        assertEquals(listOf(expectedCitation), service.getAllSeqSetCitations())
        assertEquals(listOf(citationSource), service.getSeqSetCitations(cited.seqSetId, 1))
    }

    @Test
    fun `WHEN adding a curated citation for a seqSet that does not exist THEN it is not found`() {
        val exception = assertThrows<NotFoundException> {
            service.addCuratedCitation(AddSeqSetCitationRequest(citationSource, listOf("$NON_EXISTENT_SEQSET_ID.1")))
        }

        assertEquals("The following SeqSets do not exist: $NON_EXISTENT_SEQSET_ID.1", exception.message)
    }

    @Test
    fun `GIVEN a curated citation WHEN adding it again for another seqSet THEN both seqSets are linked`() {
        val firstSeqSet = service.createSeqSet(user, seqSet)
        val secondSeqSet = service.createSeqSet(user, seqSet)
        val updatedSource = citationSource.copy(title = "Updated title")
        service.addCuratedCitation(curatedCitation(citationSource, firstSeqSet))

        val citation = service.addCuratedCitation(curatedCitation(updatedSource, secondSeqSet))

        assertEquals(updatedSource, citation.source)
        assertEquals(setOf(firstSeqSet, secondSeqSet), citation.seqSets.toSet())
        assertEquals(listOf(updatedSource), service.getAllSeqSetCitations().map { it.source })
    }

    @Test
    fun `GIVEN a crossref citation WHEN adding a curated citation with the same DOI THEN it is rejected`() {
        val cited = createSeqSetWithDOI()
        addCrossRefCitation(citationSource, cited)

        assertThrows<UnprocessableEntityException> {
            service.addCuratedCitation(curatedCitation(citationSource.copy(title = "Updated title"), cited))
        }
        assertEquals(
            listOf(AdminSeqSetCitation(citationSource, listOf(cited), CitationOrigin.CROSSREF)),
            service.getAllSeqSetCitations(),
        )
    }

    @Test
    fun `GIVEN a curated citation WHEN deleting it THEN it is removed`() {
        val cited = service.createSeqSet(user, seqSet)
        service.addCuratedCitation(curatedCitation(citationSource, cited))

        service.deleteCuratedCitation(citationSource.sourceDOI)

        assertEquals(emptyList<AdminSeqSetCitation>(), service.getAllSeqSetCitations())
    }

    @Test
    fun `WHEN deleting a citation that does not exist THEN it is not found`() {
        val exception = assertThrows<NotFoundException> { service.deleteCuratedCitation(citationSource.sourceDOI) }

        assertEquals("Citation source ${citationSource.sourceDOI} does not exist", exception.message)
    }

    @Test
    fun `GIVEN a crossref citation WHEN deleting it THEN it is rejected`() {
        addCrossRefCitation(citationSource, createSeqSetWithDOI())

        assertThrows<UnprocessableEntityException> { service.deleteCuratedCitation(citationSource.sourceDOI) }
        assertEquals(listOf(citationSource), service.getAllSeqSetCitations().map { it.source })
    }

    @Test
    fun `WHEN getting the author profile of a user THEN the profile is returned`() {
        assertEquals(
            AuthorProfile(
                username = DEFAULT_USER_NAME,
                firstName = "Test",
                lastName = "User",
                emailDomain = "example.com",
                university = "Test University",
            ),
            service.getAuthorProfile(DEFAULT_USER_NAME),
        )
    }

    @Test
    fun `WHEN getting the author profile of a user that does not exist THEN it is not found`() {
        val exception = assertThrows<NotFoundException> { service.getAuthorProfile(NON_EXISTENT_USER_NAME) }

        assertEquals("Author profile $NON_EXISTENT_USER_NAME does not exist", exception.message)
    }

    @Test
    fun `GIVEN a seqSet WHEN getting its author THEN the profile of its creator is returned`() {
        val seqSetId = service.createSeqSet(otherUser, seqSet).seqSetId

        assertEquals(service.getAuthorProfile(ALTERNATIVE_DEFAULT_USER_NAME), service.getSeqSetAuthor(seqSetId))
    }

    private fun createSeqSetWithDOI(records: List<SubmittedSeqSetRecord> = seqSet.records): SeqSet {
        val seqSetId = service.createSeqSet(user, seqSet.copy(records = records)).seqSetId
        return service.createSeqSetDOI(user, seqSetId, 1)
    }

    private fun addCrossRefCitation(source: CitationSource, vararg citedSeqSets: SeqSet) {
        service.updateCitationSourcesFromCrossRef(
            setOf(SeqSetCitationSource(source, citedSeqSets.map { it.seqSetDOI!! }.toSet())),
        )
    }

    companion object {
        private val user = authenticatedUser(DEFAULT_USER_NAME)
        private val otherUser = authenticatedUser(ALTERNATIVE_DEFAULT_USER_NAME)

        private val seqSet = SubmittedSeqSet(SEQSET_NAME, SEQSET_DESCRIPTION, records("$ACCESSION.1"))
        private val changedSeqSet = seqSet.copy(name = "changed name", description = "changed description")

        private val citationSource = CitationSource(
            sourceDOI = "10.5678/citing-paper",
            title = "A paper citing the seqSet",
            year = 2024,
            contributors = listOf(CitationContributor(givenName = "Jane", surname = "Doe")),
            journal = "Journal of Examples",
        )

        private fun authenticatedUser(username: String) = mockk<AuthenticatedUser>().also {
            every { it.username } returns username
        }

        private fun records(vararg accessions: String) = accessions.map { SubmittedSeqSetRecord(it) }

        private fun curatedCitation(source: CitationSource, seqSet: SeqSet) =
            AddSeqSetCitationRequest(source, listOf("${seqSet.seqSetId}.${seqSet.seqSetVersion}"))

        data class Scenario(
            val name: String,
            val call: (service: SeqSetCitationsDatabaseService, seqSetId: String, user: AuthenticatedUser) -> Unit,
        ) {
            override fun toString() = name
        }

        private val getSeqSet = Scenario("getSeqSet") { service, seqSetId, _ -> service.getSeqSet(seqSetId) }
        private val getSeqSetVersions = Scenario("getSeqSetVersions") { service, seqSetId, _ ->
            service.getSeqSetVersions(seqSetId)
        }
        private val getSeqSetRecords = Scenario("getSeqSetRecords") { service, seqSetId, _ ->
            service.getSeqSetRecords(seqSetId)
        }
        private val getSeqSetCitations = Scenario("getSeqSetCitations") { service, seqSetId, _ ->
            service.getSeqSetCitations(seqSetId)
        }
        private val getSeqSetAuthor = Scenario("getSeqSetAuthor") { service, seqSetId, _ ->
            service.getSeqSetAuthor(seqSetId)
        }
        private val updateSeqSet = Scenario("updateSeqSet") { service, seqSetId, user ->
            service.updateSeqSet(user, seqSetId, changedSeqSet)
        }
        private val createSeqSetDOI = Scenario("createSeqSetDOI") { service, seqSetId, user ->
            service.createSeqSetDOI(user, seqSetId, 1)
        }
        private val deleteSeqSet = Scenario("deleteSeqSet") { service, seqSetId, user ->
            service.deleteSeqSet(user, seqSetId, 1)
        }

        @JvmStatic
        fun functionsRequiringCreator(): List<Scenario> = listOf(updateSeqSet, createSeqSetDOI, deleteSeqSet)

        @JvmStatic
        fun functionsWithSeqSetId(): List<Scenario> = listOf(
            getSeqSet,
            getSeqSetVersions,
            getSeqSetRecords,
            getSeqSetCitations,
            getSeqSetAuthor,
            updateSeqSet,
            createSeqSetDOI,
            deleteSeqSet,
        )

        private val tooLong = "a".repeat(256)

        private fun testCase(violation: String, change: SubmittedSeqSet.() -> SubmittedSeqSet) =
            Arguments.of(violation, seqSet.change())

        @JvmStatic
        fun invalidFieldTestCases(): List<Arguments> = listOf(
            testCase("name: must not be blank") { copy(name = " ") },
            testCase("name: size must be between 0 and 255") { copy(name = tooLong) },
            testCase("description: size must be between 0 and 255") { copy(description = tooLong) },
            testCase("records: must not be empty") { copy(records = emptyList()) },
            testCase("records[0].accession: size must be between 0 and 255") { copy(records = records(tooLong)) },
        )

        @JvmStatic
        fun singleChangeTestCases(): List<Arguments> = listOf(
            testCase("name") { copy(name = "changed name") },
            testCase("description") { copy(description = "changed description") },
            testCase("whether a record is focal") {
                copy(records = listOf(SubmittedSeqSetRecord("$ACCESSION.1", isFocal = false)))
            },
        )

        data class SequenceCitationVersionCase(
            val description: String,
            val accession: String,
            val version: Long?,
            val expectedCitingSourceDOIs: Set<String>,
        ) {
            override fun toString() = description
        }

        @JvmStatic
        fun sequenceCitationVersionCases(): List<SequenceCitationVersionCase> = listOf(
            SequenceCitationVersionCase(
                description = "of an accession version THEN only citations of that exact version are returned",
                accession = ACCESSION,
                version = 1,
                expectedCitingSourceDOIs = setOf("paper-citing-$ACCESSION.1"),
            ),
            SequenceCitationVersionCase(
                description = "of another accession sharing a prefix THEN citations of the prefix are not returned",
                accession = "$ACCESSION-other",
                version = null,
                expectedCitingSourceDOIs = setOf("paper-citing-$ACCESSION-other.1"),
            ),
            SequenceCitationVersionCase(
                description = "of an accession THEN citations of all its versions and of no version are returned",
                accession = ACCESSION,
                version = null,
                expectedCitingSourceDOIs = setOf(
                    "paper-citing-$ACCESSION",
                    "paper-citing-$ACCESSION.1",
                    "paper-citing-$ACCESSION.2",
                ),
            ),
        )
    }
}

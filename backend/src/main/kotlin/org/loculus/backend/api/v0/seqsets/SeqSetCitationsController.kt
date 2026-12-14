package org.loculus.backend.api.v0.seqsets

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.auth.HiddenParam
import org.loculus.backend.config.BackendSpringProperty
import org.loculus.backend.config.ENABLE_SEQSETS_TRUE_VALUE
import org.loculus.backend.service.seqsetcitations.SeqSetCitationsDatabaseService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@Validated
@SecurityRequirement(name = "bearerAuth")
@ConditionalOnProperty(
    BackendSpringProperty.ENABLE_SEQSETS,
    havingValue = ENABLE_SEQSETS_TRUE_VALUE,
)
class SeqSetCitationsController(private val seqSetCitationsService: SeqSetCitationsDatabaseService) {
    @Operation(description = "Get a SeqSet")
    @GetMapping("/get-seqset")
    fun getSeqSet(@RequestParam seqSetId: String, @RequestParam version: Long?): List<V0SeqSet> {
        val seqSets = when (version) {
            null -> seqSetCitationsService.getSeqSetVersions(seqSetId)
            else -> listOf(seqSetCitationsService.getSeqSet(seqSetId, version))
        }
        return seqSets.map(V0SeqSet::from)
    }

    @Operation(description = "Validate SeqSet records")
    @PostMapping("/validate-seqset-records")
    fun validateSeqSetRecords(@RequestBody records: List<V0SubmittedSeqSetRecord>) =
        seqSetCitationsService.validateSeqSetRecords(records.map { it.toServiceSubmittedSeqSetRecord() })

    @Operation(description = "Create a new SeqSet with the specified data")
    @PostMapping("/create-seqset")
    fun createSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody body: V0SubmittedSeqSet,
    ): V0ResponseSeqSet = V0ResponseSeqSet.from(
        seqSetCitationsService.createSeqSet(authenticatedUser, body.toServiceSubmittedSeqSet()),
    )

    @Operation(description = "Update a SeqSet with the specified data")
    @PutMapping("/update-seqset")
    fun updateSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody body: V0SubmittedSeqSetUpdate,
    ): V0ResponseSeqSet = V0ResponseSeqSet.from(
        seqSetCitationsService.updateSeqSet(authenticatedUser, body.seqSetId, body.toServiceSubmittedSeqSet()),
    )

    @Operation(description = "Get a list of SeqSets created by the logged-in user")
    @GetMapping("/get-seqsets-of-user")
    fun getSeqSets(@HiddenParam authenticatedUser: AuthenticatedUser): List<V0SeqSet> =
        seqSetCitationsService.getSeqSetsOfUser(authenticatedUser, includePreviousVersions = true).map(V0SeqSet::from)

    @Operation(description = "Get records for a SeqSet")
    @GetMapping("/get-seqset-records")
    fun getSeqSetRecords(@RequestParam seqSetId: String, @RequestParam version: Long?): List<V0SeqSetRecord> =
        seqSetCitationsService.getSeqSetRecords(seqSetId, version).map(V0SeqSetRecord::from)

    @Operation(description = "Delete a SeqSet")
    @DeleteMapping("/delete-seqset")
    fun deleteSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestParam seqSetId: String,
        @RequestParam version: Long,
    ) = seqSetCitationsService.deleteSeqSet(authenticatedUser, seqSetId, version)

    @Operation(description = "Create and associate a DOI to a SeqSet version")
    @PostMapping("/create-seqset-doi")
    fun createSeqSetDOI(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestParam seqSetId: String,
        @RequestParam version: Long,
    ): V0ResponseSeqSet =
        V0ResponseSeqSet.from(seqSetCitationsService.createSeqSetDOI(authenticatedUser, seqSetId, version))

    @Operation(description = "Get citations for a SeqSet from publications or other sources")
    @GetMapping("/get-seqset-citations")
    fun getSeqSetCitations(@RequestParam seqSetId: String, @RequestParam version: Long): List<V0SeqSetCitation> =
        seqSetCitationsService.getSeqSetCitations(seqSetId, version).map(V0SeqSetCitation::from)

    @Operation(description = "Get all citations to all SeqSets in this instance. Restricted to super users.")
    @GetMapping("/admin/get-all-seqset-citations")
    fun getAllSeqSetCitations(): List<V0AdminSeqSetCitation> =
        seqSetCitationsService.getAllSeqSetCitations().map(V0AdminSeqSetCitation::from)

    @Operation(
        description = "Manually register a publication or other source as citing one or more SeqSets. " +
            "Restricted to super users.",
    )
    @PostMapping("/admin/add-seqset-citation")
    fun addSeqSetCitation(@RequestBody body: V0AddSeqSetCitationRequest): V0AdminSeqSetCitation =
        V0AdminSeqSetCitation.from(seqSetCitationsService.addCuratedCitation(body.toServiceAddSeqSetCitationRequest()))

    @Operation(
        description = "Delete a manually registered SeqSet citation by its source DOI. Restricted to super users.",
    )
    @DeleteMapping("/admin/delete-seqset-citation")
    fun deleteSeqSetCitation(@RequestParam sourceDOI: String) = seqSetCitationsService.deleteCuratedCitation(sourceDOI)

    @Operation(description = "Get sequence citations from publications or other sources")
    @GetMapping("/get-sequence-citations")
    fun getSequenceCitations(@RequestParam accession: String, @RequestParam version: Long?): List<V0SequenceCitation> =
        seqSetCitationsService.getSequenceCitations(accession, version).map(V0SequenceCitation::from)

    @Operation(description = "Get an author")
    @GetMapping("/get-author")
    fun getAuthor(@RequestParam username: String): V0AuthorProfile =
        V0AuthorProfile.from(seqSetCitationsService.getAuthorProfile(username))
}

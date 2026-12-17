package org.loculus.backend.api.v1.seqsets

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletResponse
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.auth.HiddenParam
import org.loculus.backend.config.BackendSpringProperty
import org.loculus.backend.config.ENABLE_SEQSETS_TRUE_VALUE
import org.loculus.backend.config.V1_API_VERSION
import org.loculus.backend.errors.BadRequestException
import org.loculus.backend.service.seqsetcitations.SeqSetCitationsDatabaseService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder

private object StatusDescriptions {
    const val UNAUTHORIZED = "No bearer token was sent, or the bearer token is invalid or expired."
    const val TOKEN_INVALID_EXPIRED = "The bearer token is invalid or expired."
    const val UNSUPPORTED_MEDIA_TYPE = "The `Content-Type` header is missing or is not a JSON type."
    const val READ_ONLY = "The instance is in read-only mode."
    const val INVALID_REQUEST_BODY =
        "The request body is missing, is not valid JSON, or doesn't match the expected format."
    const val INVALID_VERSION = "The version in `seqSetId` is not an integer."
    const val VERSION_NOT_ALLOWED = "`seqSetId` includes a version."
    const val VERSION_REQUIRED = "`seqSetId` does not include a version."
    const val USER_NOT_CREATOR = "The requesting user is not the creator of the SeqSet."
    const val USER_NOT_SUPERUSER = "The requesting user is not a superuser."
    const val SEQSET_NOT_FOUND = "The SeqSet could not be found."
    const val SEQSET_VERSION_NOT_FOUND = "The SeqSet or SeqSet version could not be found."
}
private const val SEQSET_ID_DESCRIPTION =
    "The ID of the SeqSet. Can be either versioned or unversioned. " +
        "If no version is provided, defaults to the latest version."
private const val UNVERSIONED_SEQSET_ID_DESCRIPTION = "The ID of the SeqSet. A version must not be provided."
private const val VERSIONED_SEQSET_ID_DESCRIPTION = "The ID of the SeqSet. A version must also be provided."

private fun parseSeqSetId(seqSetId: String): Pair<String, Long?> {
    if ('.' !in seqSetId) {
        return seqSetId to null
    }
    val version = seqSetId.substringAfterLast('.').toLongOrNull()
        ?: throw BadRequestException("The version in SeqSet ID $seqSetId is not an integer.")
    return seqSetId.substringBeforeLast('.') to version
}

private fun parseVersionedSeqSetId(seqSetId: String): Pair<String, Long> {
    val (id, version) = parseSeqSetId(seqSetId)
    return id to (version ?: throw BadRequestException("SeqSet ID $seqSetId must include a version."))
}

private fun requireUnversionedSeqSetId(seqSetId: String) {
    if ('.' in seqSetId) {
        throw BadRequestException("SeqSet ID $seqSetId must not include a version.")
    }
}

@Tag(
    name = "SeqSets",
    description = "Create, update, get and delete SeqSets, create DOIs for them, and list and manage their citations.",
)
@RestController
@RequestMapping("/$V1_API_VERSION")
@SecurityRequirement(name = "bearerAuth")
@ConditionalOnProperty(BackendSpringProperty.ENABLE_SEQSETS, havingValue = ENABLE_SEQSETS_TRUE_VALUE)
class SeqSetsController(private val seqSetCitationsService: SeqSetCitationsDatabaseService) {

    @Operation(summary = "Get the details of a SeqSet", description = "Get the details of a SeqSet.")
    @ApiResponse(responseCode = "200", description = "Returns the details of the requested SeqSet.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_VERSION)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_VERSION_NOT_FOUND)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seqsets/{seqSetId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSeqSet(
        @Parameter(
            description = SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): V1SeqSet {
        val (id, version) = parseSeqSetId(seqSetId)
        return V1SeqSet.from(seqSetCitationsService.getSeqSet(id, version))
    }

    @Operation(summary = "List the records of a SeqSet", description = "List the records of a SeqSet.")
    @ApiResponse(responseCode = "200", description = "Returns the records of the requested SeqSet.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_VERSION)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_VERSION_NOT_FOUND)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seqsets/{seqSetId}/records", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSeqSetRecords(
        @Parameter(
            description = SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): List<V1SeqSetRecord> {
        val (id, version) = parseSeqSetId(seqSetId)
        return seqSetCitationsService.getSeqSetRecords(id, version).map(V1SeqSetRecord::from)
    }

    @Operation(summary = "List the citations of a SeqSet", description = "List the citations of a SeqSet.")
    @ApiResponse(responseCode = "200", description = "Returns the citations of the requested SeqSet.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_VERSION)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_VERSION_NOT_FOUND)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seqsets/{seqSetId}/citations", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSeqSetCitations(
        @Parameter(
            description = SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): List<V1CitationSource> {
        val (id, version) = parseSeqSetId(seqSetId)
        return seqSetCitationsService.getSeqSetCitations(id, version).map(V1CitationSource::from)
    }

    @Operation(summary = "List the versions of a SeqSet", description = "List the versions of a SeqSet.")
    @ApiResponse(
        responseCode = "200",
        description = "Returns a list of SeqSet versions, each with details for that SeqSet version.",
    )
    @ApiResponse(responseCode = "400", description = StatusDescriptions.VERSION_NOT_ALLOWED)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_NOT_FOUND)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seqsets/{seqSetId}/versions", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSeqSetVersions(
        @Parameter(
            description = UNVERSIONED_SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): List<V1SeqSet> {
        requireUnversionedSeqSetId(seqSetId)
        return seqSetCitationsService.getSeqSetVersions(seqSetId).map(V1SeqSet::from)
    }

    @Operation(summary = "Get the author of a SeqSet", description = "Get the author of a SeqSet.")
    @ApiResponse(responseCode = "200", description = "Returns the author of the requested SeqSet.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_VERSION)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ApiResponse(
        responseCode = "404",
        description = "The SeqSet, SeqSet version, or its author could not be found.",
    )
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seqsets/{seqSetId}/author", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSeqSetAuthor(
        @Parameter(
            description = SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): V1AuthorProfile {
        val (id, version) = parseSeqSetId(seqSetId)
        return V1AuthorProfile.from(seqSetCitationsService.getSeqSetAuthor(id, version))
    }

    @Operation(
        summary = "List the requesting user's SeqSets",
        description = "List the SeqSets of the requesting user.",
    )
    @ApiResponse(
        responseCode = "200",
        description =
        "Returns details of the latest versions of all SeqSets of the requesting user, " +
            "including their previous versions if `includePreviousVersions` is `true`.",
    )
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/me/seqsets", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getUserSeqSets(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(description = "Whether to also return the previous versions of each SeqSet.")
        @RequestParam(defaultValue = "false")
        includePreviousVersions: Boolean,
    ): List<V1SeqSet> =
        seqSetCitationsService.getSeqSetsOfUser(authenticatedUser, includePreviousVersions).map(V1SeqSet::from)

    @Operation(summary = "Create a SeqSet", description = "Create a new SeqSet.")
    @ApiResponse(
        responseCode = "201",
        description =
        "The SeqSet was created. Returns the details of the created SeqSet, with a `Location` header giving its path.",
    )
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_REQUEST_BODY)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "415", description = StatusDescriptions.UNSUPPORTED_MEDIA_TYPE)
    @ApiResponse(responseCode = "422", description = "A field in the request body fails validation.")
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping("/seqsets", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun createSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(description = "Details and records of the SeqSet being created.")
        @RequestBody
        seqSet: V1SubmittedSeqSet,
        response: HttpServletResponse,
    ): V1SeqSet {
        val createdSeqSet = seqSetCitationsService.createSeqSet(authenticatedUser, seqSet.toServiceSubmittedSeqSet())
        val location = ServletUriComponentsBuilder.fromCurrentRequest()
            .path("/{seqSetId}")
            .buildAndExpand(createdSeqSet.seqSetId)
            .toUri().rawPath
        response.setHeader(HttpHeaders.LOCATION, location)
        return V1SeqSet.from(createdSeqSet)
    }

    @Operation(
        summary = "Update a SeqSet",
        description =
        "Update the details or records of a SeqSet. The requesting user must be the creator of the SeqSet.",
    )
    @ApiResponse(
        responseCode = "200",
        description =
        "The SeqSet was updated. Creates a new version of the SeqSet, and returns the details of the new version.",
    )
    @ApiResponse(
        responseCode = "400",
        description =
        "`seqSetId` includes a version, or the request body is missing, is not valid JSON, or doesn't match the expected format.",
    )
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_CREATOR)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_NOT_FOUND)
    @ApiResponse(responseCode = "415", description = StatusDescriptions.UNSUPPORTED_MEDIA_TYPE)
    @ApiResponse(
        responseCode = "422",
        description = "A field in the request body fails validation, or the request makes no changes to the SeqSet.",
    )
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.OK)
    @PutMapping("/seqsets/{seqSetId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun updateSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(
            description = UNVERSIONED_SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
        @Parameter(description = "Details and records of the SeqSet being updated.")
        @RequestBody
        seqSet: V1SubmittedSeqSet,
    ): V1SeqSet {
        requireUnversionedSeqSetId(seqSetId)
        return V1SeqSet.from(
            seqSetCitationsService.updateSeqSet(authenticatedUser, seqSetId, seqSet.toServiceSubmittedSeqSet()),
        )
    }

    @Operation(
        summary = "Create a DOI for a SeqSet version",
        description =
        "Create a DOI for a particular SeqSet version. The requesting user must be the creator of the SeqSet.",
    )
    @ApiResponse(
        responseCode = "200",
        description =
        "The SeqSet DOI was created. Returns the details of the SeqSet version, including the generated DOI.",
    )
    @ApiResponse(responseCode = "400", description = StatusDescriptions.VERSION_REQUIRED)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_CREATOR)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_VERSION_NOT_FOUND)
    @ApiResponse(responseCode = "422", description = "The SeqSet version already has a DOI.")
    @ApiResponse(
        responseCode = "429",
        description = "The requesting user has reached the limit of DOIs created per week.",
    )
    @ApiResponse(
        responseCode = "503",
        description = "The instance is in read-only mode, or creating DOIs is not enabled on this instance.",
    )
    @ResponseStatus(HttpStatus.OK)
    @PostMapping("/seqsets/{seqSetId}/doi", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun createSeqSetDOI(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(
            description = VERSIONED_SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ): V1SeqSet {
        val (id, version) = parseVersionedSeqSetId(seqSetId)
        return V1SeqSet.from(seqSetCitationsService.createSeqSetDOI(authenticatedUser, id, version))
    }

    @Operation(
        summary = "Delete a SeqSet version",
        description =
        "Delete a particular SeqSet version. Versions with DOIs cannot be deleted. " +
            "The requesting user must be the creator of the SeqSet.",
    )
    @ApiResponse(responseCode = "204", description = "The SeqSet version was deleted.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.VERSION_REQUIRED)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_CREATOR)
    @ApiResponse(responseCode = "404", description = StatusDescriptions.SEQSET_VERSION_NOT_FOUND)
    @ApiResponse(responseCode = "422", description = "The SeqSet version has a DOI.")
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/seqsets/{seqSetId}")
    fun deleteSeqSet(
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(
            description = VERSIONED_SEQSET_ID_DESCRIPTION,
        ) @PathVariable seqSetId: String,
    ) {
        val (id, version) = parseVersionedSeqSetId(seqSetId)
        seqSetCitationsService.deleteSeqSet(authenticatedUser, id, version)
    }

    @Operation(summary = "Validate SeqSet records", description = "Validate SeqSet records.")
    @ApiResponse(responseCode = "204", description = "The records are valid.")
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_REQUEST_BODY)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "415", description = StatusDescriptions.UNSUPPORTED_MEDIA_TYPE)
    @ApiResponse(
        responseCode = "422",
        description =
        "No records were given, an accession appears more than once, or an accession does not exist or is not released.",
    )
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PostMapping("/seqsets/records/validate")
    fun validateSeqSetRecords(
        @Parameter(description = "The records to validate.")
        @RequestBody
        records: List<V1SubmittedSeqSetRecord?>,
    ) = seqSetCitationsService.validateSeqSetRecords(
        records.map { it?.toServiceSubmittedSeqSetRecord() ?: throw BadRequestException("Records must not be null.") },
    )

    @Operation(
        summary = "List the citation sources of all SeqSets",
        description = "List the citation sources of all SeqSets. The requesting user must be a superuser.",
    )
    @ApiResponse(
        responseCode = "200",
        description = "Returns the citation sources of all SeqSets, each with a list of the SeqSets that were cited.",
    )
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_SUPERUSER)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/admin/seqsets/citations", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getAllSeqSetCitations(): List<V1AdminSeqSetCitation> =
        seqSetCitationsService.getAllSeqSetCitations().map(V1AdminSeqSetCitation::from)

    @Operation(
        summary = "Add a citation source",
        description =
        "Add a publication or other source as citing one or more SeqSet versions. " +
            "If a manually added citation source with the same DOI already exists, it is updated and " +
            "the SeqSet versions are added to it. The requesting user must be a superuser.",
    )
    @ApiResponse(
        responseCode = "200",
        description = "The citation source was added. Returns the citation source, with the SeqSets it cites.",
    )
    @ApiResponse(responseCode = "400", description = StatusDescriptions.INVALID_REQUEST_BODY)
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_SUPERUSER)
    @ApiResponse(responseCode = "404", description = "A SeqSet or SeqSet version could not be found.")
    @ApiResponse(responseCode = "415", description = StatusDescriptions.UNSUPPORTED_MEDIA_TYPE)
    @ApiResponse(
        responseCode = "422",
        description =
        "`doi` or `title` is empty, `seqSetIds` is empty, a SeqSet ID does not include a version, " +
            "or a citation source with this DOI was found through CrossRef.",
    )
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.OK)
    @PostMapping("/admin/seqsets/citations", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun addSeqSetCitation(
        @Parameter(description = "The citation source and the SeqSet versions it cites.")
        @RequestBody
        citation: V1AddSeqSetCitationRequest,
    ): V1AdminSeqSetCitation = V1AdminSeqSetCitation.from(
        seqSetCitationsService.addCuratedCitation(citation.toServiceAddSeqSetCitationRequest()),
    )

    @Operation(
        summary = "Delete a citation source",
        description = "Delete a manually added citation source by its DOI. The requesting user must be a superuser.",
    )
    @ApiResponse(responseCode = "204", description = "The citation source was deleted.")
    @ApiResponse(responseCode = "400", description = "`sourceDOI` is missing.")
    @ApiResponse(responseCode = "401", description = StatusDescriptions.UNAUTHORIZED)
    @ApiResponse(responseCode = "403", description = StatusDescriptions.USER_NOT_SUPERUSER)
    @ApiResponse(responseCode = "404", description = "The citation source could not be found.")
    @ApiResponse(
        responseCode = "422",
        description = "The citation source was found through CrossRef, not added manually.",
    )
    @ApiResponse(responseCode = "503", description = StatusDescriptions.READ_ONLY)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @DeleteMapping("/admin/seqsets/citations")
    fun deleteSeqSetCitation(
        @Parameter(description = "The DOI of the citation source.")
        @RequestParam
        sourceDOI: String,
    ) = seqSetCitationsService.deleteCuratedCitation(sourceDOI)

    @Operation(
        summary = "List the citations of a sequence entry",
        description = "List citations across all versions of a sequence entry.",
    )
    @ApiResponse(responseCode = "200", description = "Returns the citations of the requested sequence entry.")
    @ApiResponse(responseCode = "400", description = "`accession` includes a version.")
    @ApiResponse(responseCode = "401", description = StatusDescriptions.TOKEN_INVALID_EXPIRED)
    @ResponseStatus(HttpStatus.OK)
    @GetMapping("/seq/{accession}/citations", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSequenceCitations(
        @Parameter(
            description = "The accession of the sequence entry. A version must not be provided.",
        ) @PathVariable accession: String,
    ): List<V1SequenceCitation> {
        if ('.' in accession) {
            throw BadRequestException("Accession $accession must not include a version.")
        }
        return seqSetCitationsService.getSequenceCitations(accession).map(V1SequenceCitation::from)
    }
}

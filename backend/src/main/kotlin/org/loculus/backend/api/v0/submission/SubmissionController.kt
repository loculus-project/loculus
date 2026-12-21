package org.loculus.backend.api.v0.submission

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import mu.KotlinLogging
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.loculus.backend.api.LoculusCustomHeaders.X_CHANGES_CURSOR
import org.loculus.backend.api.LoculusCustomHeaders.X_TOTAL_RECORDS
import org.loculus.backend.auth.AuthenticatedUser
import org.loculus.backend.auth.HiddenParam
import org.loculus.backend.config.BackendConfig
import org.loculus.backend.errors.BadRequestException
import org.loculus.backend.errors.UnprocessableEntityException
import org.loculus.backend.log.ORGANISM_MDC_KEY
import org.loculus.backend.log.REQUEST_ID_MDC_KEY
import org.loculus.backend.log.RequestIdContext
import org.loculus.backend.metrics.EXTRACT_UNPROCESSED_DATA_ENDPOINT
import org.loculus.backend.metrics.GET_RELEASED_DATA_CHANGES_ENDPOINT
import org.loculus.backend.metrics.GET_RELEASED_DATA_ENDPOINT
import org.loculus.backend.metrics.GET_SUBMITTED_DATA_ENDPOINT
import org.loculus.backend.metrics.GET_SUBMITTED_METADATA_ENDPOINT
import org.loculus.backend.metrics.STREAM_SUBMITTED_DATA_PHASE
import org.loculus.backend.metrics.SubmissionMetrics
import org.loculus.backend.metrics.readPhaseForEndpoint
import org.loculus.backend.model.ACCESSION_HEADER
import org.loculus.backend.model.FASTA_IDS_HEADER
import org.loculus.backend.model.FASTA_IDS_SEPARATOR
import org.loculus.backend.model.METADATA_ID_HEADER
import org.loculus.backend.model.RELEASED_DATA_RELATED_TABLES
import org.loculus.backend.model.ReleasedDataModel
import org.loculus.backend.model.SubmissionParams
import org.loculus.backend.model.SubmitModel
import org.loculus.backend.service.datauseterms.DataUseTermsPreconditionValidator
import org.loculus.backend.service.groupmanagement.GroupManagementPreconditionValidator
import org.loculus.backend.service.submission.CursorValidation
import org.loculus.backend.service.submission.PreprocessingQueueState
import org.loculus.backend.service.submission.ReleasedDataChangesCursor
import org.loculus.backend.service.submission.ReleasedDataChangesService
import org.loculus.backend.service.submission.SubmissionDatabaseService
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.AccessionVersionsFilterWithApprovalScope
import org.loculus.backend.types.AccessionVersionsFilterWithDeletionScope
import org.loculus.backend.types.AccessionsToRevokeWithComment
import org.loculus.backend.types.CompressionFormat
import org.loculus.backend.types.DataUseTerms
import org.loculus.backend.types.DataUseTermsType
import org.loculus.backend.types.EditedSequenceEntryData
import org.loculus.backend.types.ExternalSubmittedData
import org.loculus.backend.types.GetSequenceResponse
import org.loculus.backend.types.GetSubmittedDataRequest
import org.loculus.backend.types.Organism
import org.loculus.backend.types.ProcessedData
import org.loculus.backend.types.ProcessingResult
import org.loculus.backend.types.SequenceEntryVersionToEdit
import org.loculus.backend.types.Status
import org.loculus.backend.types.SubmissionIdMapping
import org.loculus.backend.types.SubmittedProcessedData
import org.loculus.backend.types.UnprocessedData
import org.loculus.backend.utils.Accession
import org.loculus.backend.utils.FastaEntry
import org.loculus.backend.utils.FastaWriter
import org.loculus.backend.utils.GetSubmittedDataHelpers
import org.loculus.backend.utils.IteratorStreamer
import org.loculus.backend.utils.TsvWriter
import org.loculus.backend.utils.makeUniqueIds
import org.slf4j.MDC
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

private val log = KotlinLogging.logger { }
private val SUBMITTED_DATA_DOWNLOAD_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")

const val MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES = 500

@RestController
@RequestMapping("/{organism}")
@Validated
@SecurityRequirement(name = "bearerAuth")
open class SubmissionController(
    private val submitModel: SubmitModel,
    private val releasedDataModel: ReleasedDataModel,
    private val submissionDatabaseService: SubmissionDatabaseService,
    private val iteratorStreamer: IteratorStreamer,
    private val requestIdContext: RequestIdContext,
    private val backendConfig: BackendConfig,
    private val groupManagementPreconditionValidator: GroupManagementPreconditionValidator,
    private val dataUseTermsPreconditionValidator: DataUseTermsPreconditionValidator,
    private val submissionMetrics: SubmissionMetrics,
    private val releasedDataChangesService: ReleasedDataChangesService,
) {
    @Operation(description = SUBMIT_DESCRIPTION)
    @ApiResponse(responseCode = "200", description = SUBMIT_RESPONSE_DESCRIPTION)
    @ApiResponse(responseCode = "400", description = SUBMIT_ERROR_RESPONSE)
    @PostMapping("/submit", consumes = ["multipart/form-data"])
    fun submit(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(description = GROUP_ID_DESCRIPTION) @RequestParam groupId: Int,
        @Parameter(description = METADATA_FILE_DESCRIPTION) @RequestParam metadataFile: MultipartFile,
        @Parameter(description = SEQUENCE_FILE_DESCRIPTION) @RequestParam sequenceFile: MultipartFile?,
        @Parameter(
            description =
            "Data Use terms under which data is released. Mandatory when data use terms are enabled for this Instance.",
        ) @RequestParam dataUseTermsType: DataUseTermsType?,
        @Parameter(
            description =
            "Mandatory when data use terms are set to 'RESTRICTED'." +
                " It is the date when the sequence entries will become 'OPEN'." +
                " Format: YYYY-MM-DD",
        ) @RequestParam restrictedUntil: String?,
    ): List<SubmissionIdMapping> {
        groupManagementPreconditionValidator.validateUserIsAllowedToModifyGroup(groupId, authenticatedUser)
        val dataUseTerms = dataUseTermsPreconditionValidator.constructDataUseTermsAndValidate(
            dataUseTermsType,
            restrictedUntil,
        )

        val params = SubmissionParams.OriginalSubmissionParams(
            organism,
            authenticatedUser,
            metadataFile,
            sequenceFile,
            groupId,
            dataUseTerms,
        )
        return submitModel.processSubmissions(UUID.randomUUID().toString(), params)
    }

    @Operation(description = REVISE_DESCRIPTION)
    @ApiResponse(responseCode = "200", description = REVISE_RESPONSE_DESCRIPTION)
    @PostMapping("/revise", consumes = ["multipart/form-data"])
    fun revise(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(description = REVISED_METADATA_FILE_DESCRIPTION) @RequestParam metadataFile: MultipartFile,
        @Parameter(description = SEQUENCE_FILE_DESCRIPTION) @RequestParam sequenceFile: MultipartFile?,
    ): List<SubmissionIdMapping> {
        val params = SubmissionParams.RevisionSubmissionParams(
            organism,
            authenticatedUser,
            metadataFile,
            sequenceFile,
        )
        return submitModel.processSubmissions(UUID.randomUUID().toString(), params)
    }

    @Operation(description = EXTRACT_UNPROCESSED_DATA_DESCRIPTION)
    @ApiResponse(
        responseCode = "200",
        description = EXTRACT_UNPROCESSED_DATA_RESPONSE_DESCRIPTION,
        content = [
            Content(
                schema = Schema(implementation = UnprocessedData::class),
            ),
        ],
        headers = [
            Header(
                name = "eTag",
                description = "Last database write Etag",
                schema = Schema(type = "integer"),
            ),
        ],
    )
    @ApiResponse(
        responseCode = "304",
        description =
        "No database changes since last request " +
            "(Etag in HttpHeaders.IF_NONE_MATCH matches lastDatabaseWriteETag)",
    )
    @ApiResponse(responseCode = "422", description = EXTRACT_UNPROCESSED_DATA_ERROR_RESPONSE)
    @PostMapping("/extract-unprocessed-data", produces = [MediaType.APPLICATION_NDJSON_VALUE])
    fun extractUnprocessedData(
        @PathVariable @Valid organism: Organism,
        @RequestParam @Max(
            value = MAX_EXTRACTED_SEQUENCE_ENTRIES,
            message = "You can extract at max $MAX_EXTRACTED_SEQUENCE_ENTRIES sequence entries at once.",
        ) numberOfSequenceEntries: Int,
        @RequestParam pipelineVersion: Long,
        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<StreamingResponseBody> {
        val requestStartNanos = System.nanoTime()
        val currentProcessingPipelineVersion = submissionDatabaseService.getCurrentProcessingPipelineVersion(organism)
        if (pipelineVersion < currentProcessingPipelineVersion) {
            submissionMetrics.recordPollingRequest(
                EXTRACT_UNPROCESSED_DATA_ENDPOINT,
                organism.name,
                HttpStatus.UNPROCESSABLE_CONTENT,
                requestStartNanos,
            )
            throw UnprocessableEntityException(
                "The processing pipeline version $pipelineVersion is not accepted " +
                    "anymore. The current pipeline version is $currentProcessingPipelineVersion.",
            )
        }

        // Scope ETag to requested pipeline version and organism
        val lastDatabaseWriteETag = releasedDataModel.getLastDatabaseWriteETag(
            organism = organism,
            pipelineVersion = pipelineVersion,
        )
        if (ifNoneMatch == lastDatabaseWriteETag) {
            submissionMetrics.recordPollingRequest(
                EXTRACT_UNPROCESSED_DATA_ENDPOINT,
                organism.name,
                HttpStatus.NOT_MODIFIED,
                requestStartNanos,
            )
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(lastDatabaseWriteETag).build()
        }

        // Register the version and fill its queue in separate transactions.
        val queueState = submissionDatabaseService.registerPreprocessingQueueVersion(organism, pipelineVersion)
        if (queueState == PreprocessingQueueState.NEEDS_BACKFILL) {
            submissionDatabaseService.backfillPreprocessingQueue(organism, pipelineVersion)
        }

        val headers = HttpHeaders()
        headers.contentType = MediaType.parseMediaType(MediaType.APPLICATION_NDJSON_VALUE)
        // A backfill changes the etag, so the response carries the value from after it.
        headers.eTag = if (queueState == PreprocessingQueueState.NEEDS_BACKFILL) {
            releasedDataModel.getLastDatabaseWriteETag(organism = organism, pipelineVersion = pipelineVersion)
        } else {
            lastDatabaseWriteETag
        }
        val streamBody = streamTransactioned(
            endpoint = EXTRACT_UNPROCESSED_DATA_ENDPOINT,
            organism = organism,
            requestStartNanos = requestStartNanos,
        ) {
            submissionDatabaseService.streamUnprocessedSubmissions(numberOfSequenceEntries, organism, pipelineVersion)
        }
        return ResponseEntity(streamBody, headers, HttpStatus.OK)
    }

    @Operation(
        description = SUBMIT_PROCESSED_DATA_DESCRIPTION,
        requestBody = SwaggerRequestBody(
            content = [
                Content(
                    mediaType = MediaType.APPLICATION_NDJSON_VALUE,
                    schema = Schema(implementation = SubmittedProcessedData::class),
                ),
            ],
        ),
        parameters = [
            Parameter(
                name = "pipelineVersion",
                description = "Version of the processing pipeline",
                required = true,
                schema = Schema(implementation = Int::class),
            ),
        ],
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @ApiResponse(responseCode = "400", description = "On invalid NDJSON line. Rolls back the whole transaction.")
    @ApiResponse(responseCode = "422", description = SUBMIT_PROCESSED_DATA_ERROR_RESPONSE_DESCRIPTION)
    @PostMapping("/submit-processed-data", consumes = [MediaType.APPLICATION_NDJSON_VALUE])
    fun submitProcessedData(
        @PathVariable @Valid organism: Organism,
        @RequestParam pipelineVersion: Long,
        request: HttpServletRequest,
    ) = submissionDatabaseService.updateProcessedData(request.inputStream, organism, pipelineVersion)

    @Operation(
        description = SUBMIT_EXTERNAL_METADATA_DESCRIPTION,
        requestBody = SwaggerRequestBody(
            content = [
                Content(
                    mediaType = MediaType.APPLICATION_NDJSON_VALUE,
                    schema = Schema(
                        implementation = ExternalSubmittedData::class,
                    ),
                ),
            ],
        ),
    )
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @ApiResponse(
        responseCode = "400",
        description = "On invalid NDJSON line. Rolls back the whole transaction.",
    )
    @ApiResponse(
        responseCode = "422",
        description = SUBMIT_EXTERNAL_METADATA_ERROR_RESPONSE_DESCRIPTION,
    )
    @PostMapping("/submit-external-metadata", consumes = [MediaType.APPLICATION_NDJSON_VALUE])
    fun submitExternalMetadata(
        @PathVariable @Valid organism: Organism,
        @Parameter(
            description = (
                "Name of the pipeline submitting the external metadata update. This should match the " +
                    "externalMetadataUpdater value of the externalMetadata fields (in the backend_config.json) that are being updated."
                ),
        ) @RequestParam externalMetadataUpdater: String,
        request: HttpServletRequest,
    ) {
        submissionDatabaseService.updateExternalMetadata(
            request.inputStream,
            organism,
            externalMetadataUpdater,
        )
    }

    @Operation(description = GET_RELEASED_DATA_DESCRIPTION)
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(
        responseCode = "200",
        description = GET_RELEASED_DATA_RESPONSE_DESCRIPTION,
        content = [
            Content(
                schema = Schema(implementation = ProcessedData::class),
            ),
        ],
        headers = [
            Header(
                name = X_TOTAL_RECORDS,
                description = "The total number of records sent in responseBody",
                schema = Schema(type = "integer"),
            ),
            Header(
                name = "eTag",
                description = "Last database write Etag, combined with the current date",
                schema = Schema(type = "string"),
            ),
        ],
    )
    @ApiResponse(
        responseCode = "304",
        description =
        "No database changes since last request, and the date has not changed " +
            "(Etag in HttpHeaders.IF_NONE_MATCH matches lastDatabaseWriteETagWithDate)",
    )
    @GetMapping("/get-released-data", produces = [MediaType.APPLICATION_NDJSON_VALUE])
    fun getReleasedData(
        @PathVariable @Valid organism: Organism,
        @RequestParam compression: CompressionFormat?,
        @Parameter(
            description = "(Optional) Only retrieve all released data if Etag has changed.",
        ) @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<StreamingResponseBody> {
        val requestStartNanos = System.nanoTime()
        val lastDatabaseWriteETagWithDate = releasedDataModel.getLastDatabaseWriteETagWithDate(
            tableNames = RELEASED_DATA_RELATED_TABLES,
            organism = organism,
        )
        if (ifNoneMatch == lastDatabaseWriteETagWithDate) {
            submissionMetrics.recordPollingRequest(
                GET_RELEASED_DATA_ENDPOINT,
                organism.name,
                HttpStatus.NOT_MODIFIED,
                requestStartNanos,
            )
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(lastDatabaseWriteETagWithDate).build()
        }

        val headers = HttpHeaders()
        headers.eTag = lastDatabaseWriteETagWithDate
        headers.contentType = MediaType.APPLICATION_NDJSON
        compression?.let { headers.add(HttpHeaders.CONTENT_ENCODING, it.compressionName) }

        // Taken before the data is read, so that changes committed during the read are sent again next time.
        headers.add(X_CHANGES_CURSOR, releasedDataChangesService.currentCursor(organism).serialize())

        val totalRecords = submissionDatabaseService.countReleasedSubmissions(organism)
        headers.add(X_TOTAL_RECORDS, totalRecords.toString())
        // TODO(https://github.com/loculus-project/loculus/issues/2778)
        // There's a possibility that the totalRecords change between the count and the actual query
        // this is not too bad, if the client ends up with a few more records than expected
        // We just need to make sure the etag used is from before the count
        // Alternatively, we could read once to file while counting and then stream the file

        val streamBody = streamTransactioned(
            compressionFormat = compression,
            endpoint = GET_RELEASED_DATA_ENDPOINT,
            organism = organism,
            requestStartNanos = requestStartNanos,
        ) {
            releasedDataModel.getReleasedData(organism)
        }
        return ResponseEntity.ok().headers(headers).body(streamBody)
    }

    @Operation(
        description = "Released data of the accessions that changed since a cursor from get-released-data or an " +
            "earlier call of this endpoint. Contains all released versions of each changed accession, in the format " +
            "of get-released-data, followed by one line {\"removedAccession\": \"<accession>\"} for each " +
            "changed accession that has no released version any more. Consumers delete all their rows of every " +
            "accession in the response, then add the records. The response may contain unchanged accessions.",
    )
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(
        responseCode = "200",
        description = "NDJSON of changed records and removed accessions",
        headers = [
            Header(
                name = X_CHANGES_CURSOR,
                description = "Cursor to pass as `since` in the next call",
                schema = Schema(type = "string"),
            ),
            Header(
                name = X_TOTAL_RECORDS,
                description = "The total number of released records of the organism, after applying the changes",
                schema = Schema(type = "integer"),
            ),
            Header(
                name = "eTag",
                description = "Same ETag as get-released-data",
                schema = Schema(type = "string"),
            ),
        ],
    )
    @ApiResponse(responseCode = "304", description = "No database changes since the ETag in If-None-Match")
    @ApiResponse(responseCode = "400", description = "The cursor cannot be parsed")
    @ApiResponse(
        responseCode = "410",
        description = "The cursor expired (pipeline version or configuration changed, or it is too old). " +
            "Download all released data with get-released-data instead.",
    )
    @GetMapping("/get-released-data-changes", produces = [MediaType.APPLICATION_NDJSON_VALUE])
    fun getReleasedDataChanges(
        @PathVariable @Valid organism: Organism,
        @Parameter(description = "Cursor from the x-changes-cursor header of the previous response")
        @RequestParam since: String,
        @RequestParam compression: CompressionFormat?,
        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
    ): ResponseEntity<StreamingResponseBody> {
        val requestStartNanos = System.nanoTime()
        val cursor = ReleasedDataChangesCursor.parse(since)
            ?: throw BadRequestException("Invalid cursor: $since")

        val lastDatabaseWriteETagWithDate = releasedDataModel.getLastDatabaseWriteETagWithDate(
            tableNames = RELEASED_DATA_RELATED_TABLES,
            organism = organism,
        )
        if (ifNoneMatch == lastDatabaseWriteETagWithDate) {
            submissionMetrics.recordPollingRequest(
                GET_RELEASED_DATA_CHANGES_ENDPOINT,
                organism.name,
                HttpStatus.NOT_MODIFIED,
                requestStartNanos,
            )
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(lastDatabaseWriteETagWithDate).build()
        }

        when (val validation = releasedDataChangesService.validate(cursor, organism)) {
            is CursorValidation.Expired -> {
                log.info { "Rejecting released data changes cursor for $organism: ${validation.reason}" }
                return ResponseEntity.status(HttpStatus.GONE).build()
            }

            CursorValidation.Valid -> Unit
        }

        val headers = HttpHeaders()
        headers.eTag = lastDatabaseWriteETagWithDate
        headers.contentType = MediaType.APPLICATION_NDJSON
        compression?.let { headers.add(HttpHeaders.CONTENT_ENCODING, it.compressionName) }
        // Taken before the changes are read, so that changes committed during the read are sent again next time.
        headers.add(X_CHANGES_CURSOR, releasedDataChangesService.currentCursor(organism).serialize())
        headers.add(X_TOTAL_RECORDS, submissionDatabaseService.countReleasedSubmissions(organism).toString())

        val streamBody = streamTransactioned(
            compressionFormat = compression,
            endpoint = GET_RELEASED_DATA_CHANGES_ENDPOINT,
            organism = organism,
            requestStartNanos = requestStartNanos,
        ) {
            releasedDataModel.getReleasedDataChanges(organism, cursor)
        }
        return ResponseEntity.ok().headers(headers).body(streamBody)
    }

    @Operation(description = GET_DATA_TO_EDIT_SEQUENCE_VERSION_DESCRIPTION)
    @GetMapping("/get-data-to-edit/{accession}/{version}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSequenceEntryVersionToEdit(
        @PathVariable @Valid organism: Organism,
        @PathVariable accession: Accession,
        @PathVariable version: Long,
        @HiddenParam authenticatedUser: AuthenticatedUser,
    ): SequenceEntryVersionToEdit = submissionDatabaseService.getSequenceEntryVersionToEdit(
        authenticatedUser,
        AccessionVersion(accession, version),
        organism,
    )

    @Operation(description = SUBMIT_EDITED_DATA_DESCRIPTION)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PostMapping("/submit-edited-data", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun submitEditedData(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody editedSequenceEntryData: EditedSequenceEntryData,
    ) = submissionDatabaseService.submitEditedData(authenticatedUser, editedSequenceEntryData, organism)

    @Operation(description = GET_SEQUENCES_DESCRIPTION)
    @GetMapping("/get-sequences", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSequenceList(
        @PathVariable @Valid organism: Organism,
        @Parameter(
            description = "Filter by group ids. If not provided, all groups are considered.",
        ) @RequestParam(required = false) groupIdsFilter: List<Int>?,
        @Parameter(
            description = "Filter by status. If not provided, all statuses are considered.",
        ) @RequestParam(required = false) statusesFilter: List<Status>?,
        @Parameter(
            description = "Filter by processing result. If not provided, no filtering on processing result is done. " +
                "This only filters sequences that are actually in the PROCESSED status, and does not affect " +
                "sequences in any other status.",
        ) @RequestParam(required = false) processingResultFilter: List<ProcessingResult>?,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(
            description =
            "Part of pagination parameters. Page number starts from 0. " +
                "If page or size are not provided, all sequences are returned.",
        ) @RequestParam(required = false) page: Int?,
        @Parameter(
            description =
            "Part of pagination parameters. Number of sequences per page. " +
                "If page or size are not provided, all sequences are returned.",
        ) @RequestParam(required = false) size: Int?,
        @Parameter(
            deprecated = true,
            description = "Include compact review data and revision comparisons, without sequence strings. " +
                "Requires page >= 0 and size between 0 and 100.",
        ) @RequestParam(defaultValue = "false") includeReviewData: Boolean,
    ): GetSequenceResponse = submissionDatabaseService.getSequences(
        authenticatedUser,
        organism,
        groupIdsFilter,
        statusesFilter,
        processingResultFilter,
        page,
        size,
        includeReviewData,
    )

    @Operation(description = GET_REVIEW_DATA_DESCRIPTION)
    @GetMapping("/review-data", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getReviewData(
        @PathVariable @Valid organism: Organism,
        @Parameter(description = "Filter by group ids. If not provided, all groups are considered.")
        @RequestParam(required = false) groupIdsFilter: List<Int>?,
        @Parameter(description = "Filter by status. If not provided, all statuses are considered.")
        @RequestParam(required = false) statusesFilter: List<Status>?,
        @Parameter(description = "Filter by processing result of entries in the PROCESSED status.")
        @RequestParam(required = false) processingResultFilter: List<ProcessingResult>?,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @Parameter(description = "Page number, starting from 0.")
        @RequestParam
        @Min(0) page: Int,
        @Parameter(description = "Number of entries per page, between 0 and 100. Use 0 to only retrieve the counts.")
        @RequestParam
        @Min(0)
        @Max(100) size: Int,
    ): GetSequenceResponse = submissionDatabaseService.getSequences(
        authenticatedUser,
        organism,
        groupIdsFilter,
        statusesFilter,
        processingResultFilter,
        page,
        size,
        includeReviewData = true,
    )

    @Operation(description = "Retrieve unprocessed metadata of submitted accession versions.")
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(
        responseCode = "200",
        description = GET_UNPROCESSED_METADATA_RESPONSE_DESCRIPTION,
        headers = [
            Header(
                name = X_TOTAL_RECORDS,
                description = "The total number of records sent in responseBody",
                schema = Schema(type = "integer"),
            ),
        ],
    )
    @GetMapping("/get-submitted-metadata", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun getSubmittedMetadata(
        @PathVariable @Valid organism: Organism,
        @Parameter(
            description = "The metadata fields that should be returned. If not provided, all fields are returned.",
        ) @RequestParam(required = false) fields: List<String>?,
        @Parameter(
            description = "Filter by accession versions in 'accession.version' format. " +
                "If not provided, all accession versions are considered.",
        ) @RequestParam(required = false) accessionVersionsFilter: List<String>?,
        @Parameter(
            description = "Filter by group ids. If not provided, all groups are considered.",
        ) @RequestParam(required = false) groupIdsFilter: List<Int>?,
        @Parameter(
            description = "Filter by status. If not provided, all statuses are considered.",
        ) @RequestParam(required = false) statusesFilter: List<Status>?,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestParam compression: CompressionFormat?,
    ): ResponseEntity<StreamingResponseBody> {
        val headers = HttpHeaders()
        headers.contentType = MediaType.parseMediaType(MediaType.APPLICATION_NDJSON_VALUE)
        if (compression != null) {
            headers.add(HttpHeaders.CONTENT_ENCODING, compression.compressionName)
        }

        val parsedAccessionVersions = accessionVersionsFilter?.takeIf { it.isNotEmpty() }?.map {
            AccessionVersion.fromString(it)
        }

        val totalRecords = submissionDatabaseService.countSubmittedMetadata(
            authenticatedUser,
            organism,
            groupIdsFilter?.takeIf { it.isNotEmpty() },
            statusesFilter?.takeIf { it.isNotEmpty() },
            parsedAccessionVersions,
        )
        headers.add(X_TOTAL_RECORDS, totalRecords.toString())
        // TODO(https://github.com/loculus-project/loculus/issues/2778)
        // There's a possibility that the totalRecords change between the count and the actual query
        // this is not too bad, if the client ends up with a few more records than expected
        // We just need to make sure the etag used is from before the count
        // Alternatively, we could read once to file while counting and then stream the file

        val streamBody = streamTransactioned(
            compressionFormat = compression,
            endpoint = GET_SUBMITTED_METADATA_ENDPOINT,
            organism = organism,
        ) {
            submissionDatabaseService.streamSubmittedMetadata(
                authenticatedUser,
                organism,
                groupIdsFilter?.takeIf { it.isNotEmpty() },
                statusesFilter?.takeIf { it.isNotEmpty() },
                fields?.takeIf { it.isNotEmpty() },
                parsedAccessionVersions,
            )
        }

        return ResponseEntity(streamBody, headers, HttpStatus.OK)
    }

    @Operation(
        description = "Download submitted data (metadata and sequences) as a zip file, suitable for revisions. " +
            "It is limited to $MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES entries.",
    )
    @ResponseStatus(HttpStatus.OK)
    @PostMapping(
        "/get-submitted-data",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = ["application/zip"],
    )
    fun getSubmittedData(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody body: GetSubmittedDataRequest,
    ): ResponseEntity<StreamingResponseBody> {
        if (body.accessionVersionsFilter.isEmpty()) {
            throw BadRequestException("accessionVersionsFilter must not be empty.")
        }
        groupManagementPreconditionValidator.validateUserIsAllowedToModifyGroup(body.groupId, authenticatedUser)

        val entryCount = transaction {
            submissionDatabaseService.countSubmittedDataDownloadEntries(
                organism,
                body.groupId,
                body.accessionVersionsFilter,
            )
        }

        if (entryCount > MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES) {
            throw UnprocessableEntityException(
                "Download is limited to $MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES entries. " +
                    "Requested download would include $entryCount entries. " +
                    "Please filter fewer sequences.",
            )
        }

        val headers = HttpHeaders()
        headers.contentType = MediaType.parseMediaType("application/zip")
        headers.set(
            HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"${submittedDataDownloadFilename(organism)}\"",
        )

        val instanceConfig = backendConfig.getInstanceConfig(organism)
        val hasConsensusSequences = instanceConfig.schema.submissionDataTypes.consensusSequences
        val isMultiSegmented = instanceConfig.referenceGenome.nucleotideSequences.size > 1
        val fileCategories = if (instanceConfig.schema.submissionDataTypes.files.enabled) {
            instanceConfig.schema.submissionDataTypes.files.categories
        } else {
            emptyList()
        }

        val streamBody = StreamingResponseBody { responseBodyStream ->
            val startTime = System.currentTimeMillis()
            MDC.put(REQUEST_ID_MDC_KEY, requestIdContext.requestId)
            MDC.put(ORGANISM_MDC_KEY, organism.name)

            try {
                submissionMetrics.timeReadPhase(
                    GET_SUBMITTED_DATA_ENDPOINT,
                    organism.name,
                    STREAM_SUBMITTED_DATA_PHASE,
                ) {
                    try {
                        java.util.zip.ZipOutputStream(responseBodyStream).use { zipOut ->
                            transaction {
                                val data = submissionDatabaseService.streamSubmittedDataDownload(
                                    organism,
                                    body.groupId,
                                    body.accessionVersionsFilter,
                                ).toList()

                                // metadataIds: unique ids in the same order as the original submission ids.
                                // uniqueFastaIdsByEntry: per entry, maps the original to the unique FASTA id.
                                val metadataIds = makeUniqueIds(data.map { it.submissionId })
                                val uniqueFastaIdsByEntry =
                                    GetSubmittedDataHelpers.uniqueFastaIdsByEntry(data, isMultiSegmented)

                                zipOut.putNextEntry(java.util.zip.ZipEntry("metadata.tsv"))
                                GetSubmittedDataHelpers.writeMetadataTsv(
                                    data,
                                    metadataIds,
                                    uniqueFastaIdsByEntry,
                                    zipOut,
                                    isMultiSegmented,
                                    fileCategories,
                                )
                                zipOut.closeEntry()

                                if (hasConsensusSequences) {
                                    zipOut.putNextEntry(java.util.zip.ZipEntry("sequences.fasta"))
                                    GetSubmittedDataHelpers.writeSequencesFasta(
                                        data,
                                        metadataIds,
                                        uniqueFastaIdsByEntry,
                                        zipOut,
                                        isMultiSegmented,
                                    )
                                    zipOut.closeEntry()
                                }
                            }
                        }
                    } catch (e: Exception) {
                        val duration = System.currentTimeMillis() - startTime
                        log.error(e) { "[get-submitted-data] Error after ${duration}ms: $e" }
                        throw e
                    }
                }

                val duration = System.currentTimeMillis() - startTime
                log.info { "[get-submitted-data] Completed in ${duration}ms" }
            } finally {
                MDC.remove(REQUEST_ID_MDC_KEY)
                MDC.remove(ORGANISM_MDC_KEY)
            }
        }

        return ResponseEntity(streamBody, headers, HttpStatus.OK)
    }

    private fun submittedDataDownloadFilename(organism: Organism): String {
        val timestamp = OffsetDateTime.now(ZoneOffset.UTC).format(SUBMITTED_DATA_DOWNLOAD_TIMESTAMP_FORMAT)
        return "${organism.name}_submitted_data_$timestamp.zip"
    }

    @Operation(description = APPROVE_PROCESSED_DATA_DESCRIPTION)
    @ResponseStatus(HttpStatus.OK)
    @PostMapping("/approve-processed-data", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun approveProcessedData(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody body: AccessionVersionsFilterWithApprovalScope,
    ): List<AccessionVersion> = submissionDatabaseService.approveProcessedData(
        authenticatedUser = authenticatedUser,
        accessionVersionsFilter = body.accessionVersionsFilter,
        groupIdsFilter = body.groupIdsFilter,
        submitterNamesFilter = body.submitterNamesFilter,
        organism = organism,
        scope = body.scope,
    )

    @Operation(description = REVOKE_DESCRIPTION)
    @PostMapping("/revoke", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun revoke(
        @PathVariable @Valid organism: Organism,
        @RequestBody body: AccessionsToRevokeWithComment,
        @HiddenParam authenticatedUser: AuthenticatedUser,
    ): List<SubmissionIdMapping> =
        submissionDatabaseService.revoke(body.accessions, authenticatedUser, organism, body.versionComment)

    @Operation(description = DELETE_SEQUENCES_DESCRIPTION)
    @ResponseStatus(HttpStatus.OK)
    @DeleteMapping(
        "/delete-sequence-entry-versions",
    )
    fun deleteSequence(
        @PathVariable @Valid organism: Organism,
        @HiddenParam authenticatedUser: AuthenticatedUser,
        @RequestBody body: AccessionVersionsFilterWithDeletionScope,
    ): List<AccessionVersion> = submissionDatabaseService.deleteSequenceEntryVersions(
        body.accessionVersionsFilter,
        authenticatedUser,
        body.groupIdsFilter,
        organism,
        body.scope,
    )

    private fun <T> streamTransactioned(
        compressionFormat: CompressionFormat? = null,
        endpoint: String,
        organism: Organism,
        requestStartNanos: Long = System.nanoTime(),
        sequenceProvider: () -> Sequence<T>,
    ) = StreamingResponseBody { responseBodyStream ->
        val startTime = System.currentTimeMillis()
        MDC.put(REQUEST_ID_MDC_KEY, requestIdContext.requestId)
        MDC.put(ORGANISM_MDC_KEY, organism.name)

        try {
            submissionMetrics.timeReadPhase(endpoint, organism.name, readPhaseForEndpoint(endpoint)) {
                val outputStream = when (compressionFormat) {
                    CompressionFormat.ZSTD -> ZstdCompressorOutputStream(responseBodyStream)
                    null -> responseBodyStream
                }

                outputStream.use { stream ->
                    transaction {
                        try {
                            iteratorStreamer.streamAsNdjson(sequenceProvider(), stream)
                        } catch (e: Exception) {
                            val duration = System.currentTimeMillis() - startTime
                            log.error(e) {
                                "[$endpoint] An unexpected error occurred while streaming after " +
                                    "${duration}ms, aborting the stream: $e"
                            }
                            stream.write(
                                (
                                    "An unexpected error occurred while streaming, aborting the stream: " +
                                        "${e.message}"
                                    ).toByteArray(),
                            )
                        }
                    }
                }
            }

            val duration = System.currentTimeMillis() - startTime
            log.info { "[$endpoint] Streaming response completed in ${duration}ms" }
            submissionMetrics.recordPollingRequest(endpoint, organism.name, HttpStatus.OK, requestStartNanos)
        } finally {
            MDC.remove(REQUEST_ID_MDC_KEY)
            MDC.remove(ORGANISM_MDC_KEY)
        }
    }
}

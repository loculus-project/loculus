package org.loculus.backend.api.v0.admin

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import org.loculus.backend.model.ReleasedDataModel
import org.loculus.backend.service.submission.EnaSuppressedListService
import org.loculus.backend.service.submission.SubmissionDatabaseService
import org.loculus.backend.types.EnaSubmissionCandidates
import org.loculus.backend.types.Organism
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@Validated
@RequestMapping("/admin")
@SecurityRequirement(name = "bearerAuth")
class AdminDashboardController(
    private val submissionDatabaseService: SubmissionDatabaseService,
    private val releasedDataModel: ReleasedDataModel,
    private val enaSuppressedListService: EnaSuppressedListService,
) {
    @Operation(summary = "Get number of processed sequence entries per pipeline version and organism")
    @GetMapping("/pipeline-statistics")
    fun getPipelineStatistics(): Map<String, Map<Long, Int>> = submissionDatabaseService.getPipelineVersionStatistics()

    @Operation(summary = "Get the current processing pipeline version per organism")
    @GetMapping("/current-pipeline-versions")
    fun getCurrentPipelineVersions(): Map<String, Long> =
        submissionDatabaseService.getAllCurrentProcessingPipelineVersions()

    @Operation(
        summary = "Get a page of the sequence entries that can be deposited to ENA",
        description = "Returns the latest released version of all entries that are open, not a revocation, " +
            "not ingested from the INSDC, not suppressed and have no version-scoped external metadata from ENA. " +
            "Entries where the submitter filled in ENA external metadata fields are flagged.",
    )
    @GetMapping("/get-ena-submission-candidates")
    fun getEnaSubmissionCandidates(
        @RequestParam @Valid organism: Organism,
        @Parameter(description = "Page number, starting from 0.")
        @RequestParam
        @Min(0) page: Int,
        @Parameter(description = "Number of entries per page, between 1 and 100.")
        @RequestParam
        @Min(1)
        @Max(100) size: Int,
    ): EnaSubmissionCandidates = releasedDataModel.getEnaSubmissionCandidates(
        organism,
        enaSuppressedListService.getSuppressedAccessionVersions(),
        page,
        size,
    )
}

package org.loculus.backend.types

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Size
import org.loculus.backend.utils.Accession
import java.sql.Timestamp

data class SubmittedSeqSetRecord(
    @field:Size(max = SeqSetCitationsConstants.MAX_FIELD_LENGTH)
    val accession: Accession,
    val isFocal: Boolean = true,
)

data class SubmittedSeqSet(
    @field:NotBlank
    @field:Size(max = SeqSetCitationsConstants.MAX_FIELD_LENGTH)
    val name: String,
    @field:Size(max = SeqSetCitationsConstants.MAX_FIELD_LENGTH)
    val description: String?,
    @field:NotEmpty
    @field:Valid
    val records: List<SubmittedSeqSetRecord>,
)

data class SeqSetRecord(val accession: Accession, val isFocal: Boolean = true)

data class SeqSet(
    val seqSetId: String,
    val seqSetVersion: Long,
    val name: String,
    val createdAt: Timestamp,
    val createdBy: String,
    val description: String?,
    val seqSetDOI: String?,
)

data class CitationContributor(val givenName: String, val surname: String)

enum class CitationOrigin {
    CROSSREF,
    CURATED,
}

data class CitationSource(
    val sourceDOI: String,
    val title: String,
    val year: Int,
    val contributors: List<CitationContributor>,
    val journal: String? = null,
)

data class SeqSetCitationSource(val source: CitationSource, val seqSetDOIs: Set<String> = emptySet())

data class SeqSetCitingSequence(val seqSetId: String, val seqSetVersion: Long, val accession: Accession)

data class SequenceCitation(val source: CitationSource, val seqSets: List<SeqSetCitingSequence>)

data class AdminSeqSetCitation(val source: CitationSource, val seqSets: List<SeqSet>, val origin: CitationOrigin)

data class AddSeqSetCitationRequest(val source: CitationSource, val seqSetAccessionVersions: List<String>)

data class AuthorProfile(
    val username: String,
    val firstName: String,
    val lastName: String,
    val emailDomain: String,
    val university: String?,
)

object SeqSetCitationsConstants {
    const val DOI_WEEKLY_RATE_LIMIT = 7
    const val MAX_FIELD_LENGTH = 255
}

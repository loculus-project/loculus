package org.loculus.backend.api.v0.seqsets

import io.swagger.v3.oas.annotations.media.Schema
import org.loculus.backend.types.AccessionVersion
import org.loculus.backend.types.AddSeqSetCitationRequest
import org.loculus.backend.types.AdminSeqSetCitation
import org.loculus.backend.types.AuthorProfile
import org.loculus.backend.types.CitationContributor
import org.loculus.backend.types.CitationOrigin
import org.loculus.backend.types.CitationSource
import org.loculus.backend.types.SeqSet
import org.loculus.backend.types.SeqSetCitingSequence
import org.loculus.backend.types.SeqSetRecord
import org.loculus.backend.types.SequenceCitation
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.loculus.backend.utils.Accession
import java.sql.Timestamp

@Schema(name = "SubmittedSeqSetRecord")
data class V0SubmittedSeqSetRecord(
    @Schema(
        description = "The accession of the sequence. Optionally includes a version suffix (e.g., LOC_123456.1).",
        type = "string",
        example = "PP_123456",
    )
    val accession: Accession,
    @Schema(
        description = "Whether the record is focal or part of a background set.",
        type = "boolean",
        example = "true",
    )
    val isFocal: Boolean = true,
) {
    fun toServiceSubmittedSeqSetRecord(): SubmittedSeqSetRecord = SubmittedSeqSetRecord(
        accession = accession,
        isFocal = isFocal,
    )
}

@Schema(name = "SubmittedSeqSet")
data class V0SubmittedSeqSet(val name: String, val description: String?, val records: List<V0SubmittedSeqSetRecord>) {
    fun toServiceSubmittedSeqSet(): SubmittedSeqSet = SubmittedSeqSet(
        name = name,
        description = description,
        records = records.map { it.toServiceSubmittedSeqSetRecord() },
    )
}

@Schema(name = "SubmittedSeqSetUpdate")
data class V0SubmittedSeqSetUpdate(
    val seqSetId: String,
    val name: String,
    val description: String?,
    val records: List<V0SubmittedSeqSetRecord>,
) {
    fun toServiceSubmittedSeqSet(): SubmittedSeqSet = SubmittedSeqSet(
        name = name,
        description = description,
        records = records.map { it.toServiceSubmittedSeqSetRecord() },
    )
}

@Schema(name = "SeqSetRecord")
data class V0SeqSetRecord(val accession: Accession, val isFocal: Boolean = true) {
    companion object {
        fun from(record: SeqSetRecord): V0SeqSetRecord = V0SeqSetRecord(
            accession = record.accession,
            isFocal = record.isFocal,
        )
    }
}

@Schema(name = "SeqSet")
data class V0SeqSet(
    val seqSetId: String,
    val seqSetVersion: Long,
    val name: String,
    val createdAt: Timestamp,
    val createdBy: String,
    val description: String?,
    @Schema(
        description = "The DOI of the SeqSet.",
        type = "string",
        example = "10.1234/5678",
    )
    val seqSetDOI: String?,
) {
    companion object {
        fun from(seqSet: SeqSet): V0SeqSet = V0SeqSet(
            seqSetId = seqSet.seqSetId,
            seqSetVersion = seqSet.seqSetVersion,
            name = seqSet.name,
            createdAt = seqSet.createdAt,
            createdBy = seqSet.createdBy,
            description = seqSet.description,
            seqSetDOI = seqSet.seqSetDOI,
        )
    }
}

@Schema(name = "ResponseSeqSet")
data class V0ResponseSeqSet(val seqSetId: String, val seqSetVersion: Long) {
    companion object {
        fun from(seqSet: SeqSet): V0ResponseSeqSet = V0ResponseSeqSet(
            seqSetId = seqSet.seqSetId,
            seqSetVersion = seqSet.seqSetVersion,
        )
    }
}

@Schema(name = "CitationContributor", description = "Contributor to a citation source.")
data class V0CitationContributor(
    @Schema(example = "Jane")
    val givenName: String,
    @Schema(example = "Doe")
    val surname: String,
) {
    fun toServiceCitationContributor(): CitationContributor = CitationContributor(
        givenName = givenName,
        surname = surname,
    )

    companion object {
        fun from(contributor: CitationContributor): V0CitationContributor = V0CitationContributor(
            givenName = contributor.givenName,
            surname = contributor.surname,
        )
    }
}

@Schema(name = "CitationSource", description = "A publication or other content which cites one or more SeqSets.")
data class V0CitationSource(
    @Schema(
        description = "The DOI of the citation source.",
        example = "10.1234/5678",
    )
    val sourceDOI: String,
    @Schema(
        description = "The title of the citation source.",
        example = "Publication that references a SeqSet",
    )
    val title: String,
    @Schema(
        description = "The year the citation source was released.",
        example = "2026",
    )
    val year: Int,
    @Schema(
        description = "List of contributors to the citation source.",
    )
    val contributors: List<V0CitationContributor>,
    @Schema(
        description = "The journal in which the citation source was published, when applicable.",
        example = "Journal of Examples",
    )
    val journal: String? = null,
) {
    fun toServiceCitationSource(): CitationSource = CitationSource(
        sourceDOI = sourceDOI,
        title = title,
        year = year,
        contributors = contributors.map { it.toServiceCitationContributor() },
        journal = journal,
    )

    companion object {
        fun from(source: CitationSource): V0CitationSource = V0CitationSource(
            sourceDOI = source.sourceDOI,
            title = source.title,
            year = source.year,
            contributors = source.contributors.map(V0CitationContributor::from),
            journal = source.journal,
        )
    }
}

@Schema(name = "SeqSetCitation", description = "A citation of a SeqSet.")
data class V0SeqSetCitation(val source: V0CitationSource) {
    companion object {
        fun from(source: CitationSource): V0SeqSetCitation = V0SeqSetCitation(source = V0CitationSource.from(source))
    }
}

@Schema(name = "SeqSetCitingSequence")
data class V0SeqSetCitingSequence(
    @Schema(
        description = "The accession and version of the SeqSet that was cited.",
        type = "string",
        example = "PP_SS_1.1",
    )
    val seqSetAccessionVersion: String,
    @Schema(
        description = "The accession of the sequence within the cited SeqSet. Can be either versioned or unversioned.",
        type = "string",
        example = "PP_123456.1",
    )
    val sequenceAccession: String,
) {
    companion object {
        fun from(citingSequence: SeqSetCitingSequence): V0SeqSetCitingSequence = V0SeqSetCitingSequence(
            seqSetAccessionVersion = AccessionVersion(
                citingSequence.seqSetId,
                citingSequence.seqSetVersion,
            ).displayAccessionVersion(),
            sequenceAccession = citingSequence.accession,
        )
    }
}

@Schema(name = "SequenceCitation", description = "A citation of a sequence.")
data class V0SequenceCitation(val source: V0CitationSource, val seqSets: List<V0SeqSetCitingSequence>) {
    companion object {
        fun from(citation: SequenceCitation): V0SequenceCitation = V0SequenceCitation(
            source = V0CitationSource.from(citation.source),
            seqSets = citation.seqSets.map(V0SeqSetCitingSequence::from),
        )
    }
}

@Schema(
    name = "AdminSeqSetCitation",
    description = "A citation of one or more SeqSets, with the SeqSets it references.",
)
data class V0AdminSeqSetCitation(
    val source: V0CitationSource,
    val seqSets: List<V0SeqSet>,
    val origin: CitationOrigin,
) {
    companion object {
        fun from(citation: AdminSeqSetCitation): V0AdminSeqSetCitation = V0AdminSeqSetCitation(
            source = V0CitationSource.from(citation.source),
            seqSets = citation.seqSets.map(V0SeqSet::from),
            origin = citation.origin,
        )
    }
}

@Schema(
    name = "AddSeqSetCitationRequest",
    description = "A request to manually register a publication or other source as citing one or more SeqSets.",
)
data class V0AddSeqSetCitationRequest(
    val source: V0CitationSource,
    @Schema(
        description = "Accession versions of the SeqSets that this source cites.",
        type = "array",
        example = "[\"PP_SS_1.1\"]",
    )
    val seqSetAccessionVersions: List<String>,
) {
    fun toServiceAddSeqSetCitationRequest(): AddSeqSetCitationRequest = AddSeqSetCitationRequest(
        source = source.toServiceCitationSource(),
        seqSetAccessionVersions = seqSetAccessionVersions,
    )
}

@Schema(name = "AuthorProfile")
data class V0AuthorProfile(
    val username: String,
    val firstName: String,
    val lastName: String,
    val emailDomain: String,
    @Schema(
        description = "The university the author is affiliated with.",
        type = "string",
        example = "University of Example",
    )
    val university: String?,
) {
    companion object {
        fun from(author: AuthorProfile): V0AuthorProfile = V0AuthorProfile(
            username = author.username,
            firstName = author.firstName,
            lastName = author.lastName,
            emailDomain = author.emailDomain,
            university = author.university,
        )
    }
}

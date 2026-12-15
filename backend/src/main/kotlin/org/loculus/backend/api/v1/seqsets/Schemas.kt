package org.loculus.backend.api.v1.seqsets

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import io.swagger.v3.oas.annotations.media.Schema
import org.loculus.backend.types.AuthorProfile
import org.loculus.backend.types.SeqSet
import org.loculus.backend.types.SeqSetCitationsConstants.MAX_FIELD_LENGTH
import org.loculus.backend.types.SeqSetRecord
import org.loculus.backend.types.SubmittedSeqSet
import org.loculus.backend.types.SubmittedSeqSetRecord
import org.loculus.backend.utils.Accession
import java.sql.Timestamp

@Schema(name = "SubmittedSeqSetRecord")
data class V1SubmittedSeqSetRecord(
    @Schema(
        description = "The accession of the sequence entry. Can be either versioned or unversioned.",
        example = "LOC_000001.1",
        maxLength = MAX_FIELD_LENGTH,
    )
    val accession: Accession,
    @Schema(
        description = "Whether the record is focal or part of a background set.",
        example = "true",
        defaultValue = "true",
    )
    val isFocal: Boolean = true,
) {
    fun toServiceSubmittedSeqSetRecord(): SubmittedSeqSetRecord = SubmittedSeqSetRecord(
        accession = accession,
        isFocal = isFocal,
    )
}

@Schema(name = "SubmittedSeqSet")
data class V1SubmittedSeqSet(
    @Schema(description = "The name of the SeqSet.", example = "Example SeqSet", maxLength = MAX_FIELD_LENGTH)
    val name: String,
    @Schema(
        description = "The description of the SeqSet.",
        example = "An example SeqSet",
        maxLength = MAX_FIELD_LENGTH,
    )
    val description: String? = null,
    @Schema(description = "The records of the SeqSet.")
    @JsonSetter(contentNulls = Nulls.FAIL)
    val records: List<V1SubmittedSeqSetRecord>,
) {
    fun toServiceSubmittedSeqSet(): SubmittedSeqSet = SubmittedSeqSet(
        name = name,
        description = description,
        records = records.map { it.toServiceSubmittedSeqSetRecord() },
    )
}

@Schema(name = "SeqSetRecord")
data class V1SeqSetRecord(
    @Schema(
        description = "The accession of the sequence entry. Can be either versioned or unversioned.",
        example = "LOC_000001.1",
    )
    val accession: Accession,
    @Schema(description = "Whether the record is focal or part of a background set.", example = "true")
    val isFocal: Boolean,
) {
    companion object {
        fun from(record: SeqSetRecord): V1SeqSetRecord = V1SeqSetRecord(
            accession = record.accession,
            isFocal = record.isFocal,
        )
    }
}

@Schema(name = "SeqSet")
data class V1SeqSet(
    @Schema(description = "The ID of the SeqSet.", example = "LOC_SS_1")
    val seqSetId: String,
    @Schema(description = "The version of the SeqSet.", example = "1")
    val version: Long,
    @Schema(description = "The name of the SeqSet.", example = "Example SeqSet")
    val name: String,
    @Schema(description = "The description of the SeqSet.", example = "An example SeqSet")
    val description: String?,
    @Schema(description = "The time at which the SeqSet version was created.")
    val createdAt: Timestamp,
    @Schema(description = "The username of the creator of the SeqSet.", example = "testuser")
    val createdBy: String,
    @Schema(
        description = "The DOI of the SeqSet version. Will be `null` if no DOI was created.",
        example = "10.1234/5678",
    )
    val doi: String?,
) {
    companion object {
        fun from(seqSet: SeqSet): V1SeqSet = V1SeqSet(
            seqSetId = seqSet.seqSetId,
            version = seqSet.seqSetVersion,
            name = seqSet.name,
            description = seqSet.description,
            createdAt = seqSet.createdAt,
            createdBy = seqSet.createdBy,
            doi = seqSet.seqSetDOI,
        )
    }
}

@Schema(name = "AuthorProfile")
data class V1AuthorProfile(
    @Schema(description = "The username of the author.", example = "testuser")
    val username: String,
    @Schema(description = "The first name of the author.", example = "Jane")
    val firstName: String,
    @Schema(description = "The last name of the author.", example = "Doe")
    val lastName: String,
    @Schema(description = "The domain of the author's email address.", example = "example.org")
    val emailDomain: String,
    @Schema(description = "The university the author is affiliated with.", example = "University of Example")
    val university: String?,
) {
    companion object {
        fun from(author: AuthorProfile): V1AuthorProfile = V1AuthorProfile(
            username = author.username,
            firstName = author.firstName,
            lastName = author.lastName,
            emailDomain = author.emailDomain,
            university = author.university,
        )
    }
}

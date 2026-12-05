package org.loculus.backend.api.v0.submission

import org.loculus.backend.model.FASTA_IDS_HEADER
import org.loculus.backend.model.FASTA_IDS_SEPARATOR
import org.loculus.backend.model.METADATA_ID_HEADER

const val SUBMIT_RESPONSE_DESCRIPTION = """
Returns a list of accession, version and submissionId of the submitted sequence entries. 
The submissionId is the (locally unique) '$METADATA_ID_HEADER' provided by the submitter in the metadata file. 
The version will be 1 for every sequence. 
The accession is the (globally unique) id that the system assigned to the sequence entry. 
You can use this response to associate the user provided $METADATA_ID_HEADER with the system assigned accession.
"""

const val SUBMIT_ERROR_RESPONSE = """
The data use terms type have not been provided, even though they are enabled for this Loculus instance.
"""

const val METADATA_FILE_DESCRIPTION = """    
A TSV (tab separated values) file containing the metadata of the submitted sequence entries. 
The file may be compressed with zstd, xz, zip, gzip, lzma, bzip2 (with common extensions).
It must contain the column names.
The field '$METADATA_ID_HEADER' is required and must be unique within the provided dataset.
It is used to associate metadata to the sequences in the sequences fasta file.
"""

const val SEQUENCE_FILE_DESCRIPTION = """
A fasta file containing the unaligned nucleotide sequences of the submitted sequences.
The file may be compressed with zstd, xz, zip, gzip, lzma, bzip2 (with common extensions).
If the underlying organism has a single segment,
the headers of the fasta file must match the '$METADATA_ID_HEADER' field in the metadata file.
If the underlying organism has multiple segments,
the headers of the fasta file must be added in a '$FASTA_IDS_SEPARATOR'-separated list to the '$FASTA_IDS_HEADER'
field in the metadata file.
"""

const val GROUP_ID_DESCRIPTION = """
The group id of the submitting group which the user is a member of.
A submitting group is a set of users that share access to the same sequence entries.
"""

const val EXTRACT_UNPROCESSED_DATA_DESCRIPTION = """
Extract unprocessed accession versions. This is supposed to be used as input for the preprocessing pipeline.
Returns a stream of NDJSON and sets the status of each accession version to 'IN_PROCESSING'.
Each line carries a 'processingAttemptId' that identifies this claim and a 'leaseUntil' timestamp. If no result
arrives before the lease expires, the accession version is handed out again.
"""
const val EXTRACT_UNPROCESSED_DATA_RESPONSE_DESCRIPTION = """
Sequence data as input for the preprocessing pipeline.
The schema is to be understood per line of the NDJSON stream.
"""

const val EXTRACT_UNPROCESSED_DATA_ERROR_RESPONSE = """
The processing pipeline is outdated (i.e., the version is lower than the current version).
"""

const val SUBMIT_EDITED_DATA_DESCRIPTION = """
Submit edited data for an accession version that corrects errors found by the preprocessing pipeline 
or the user themselves. This will set the status of the accession version to
'RECEIVED' and it will be processed by the next pipeline run.
"""
const val MAX_EXTRACTED_SEQUENCE_ENTRIES = 100_000L

const val SUBMIT_PROCESSED_DATA_DESCRIPTION = """
Submit processed data as a stream of NDJSON. The schema is to be understood per line of the NDJSON stream. 
This endpoint performs validation (type validation, missing/required fields, comparison to reference genome) on the data
returned by the processing pipeline, so that it can technically be used for release. On a technical error, this endpoint
will roll back all previously inserted data. It is the responsibility of the processing pipeline to ensure that the 
content of the data is correct. If the pipeline is unable to provide valid data, it should submit the data with errors.
In this case, no validation will be performed and the status of the accession version will be set to 'HAS_ERRORS'.
The user can then edit the data and submit a corrected version.
Each line must carry the 'processingAttemptId' it was claimed with. Once a claim has expired and the entry has
been returned to the queue or handed to another pipeline, results for the old claim are rejected.
"""

const val SUBMIT_PROCESSED_DATA_ERROR_RESPONSE_DESCRIPTION = """
The submitted data cannot be written to the database, e.g. if the accession does not exist, if the processing pipeline
 is outdated (i.e., the pipeline version is lower than the current one) or if the processing pipeline submits invalid
 data. Rolls back the whole transaction.
"""

const val SUBMIT_EXTERNAL_METADATA_ERROR_RESPONSE_DESCRIPTION = """
The submitted external data cannot be written to the database, e.g. if the accession does not exist or is in the wrong
state, if the pipeline submits invalid data or if the name of external metadata updater is not known. Rolls back the whole transaction.
"""

const val GET_DATA_TO_EDIT_SEQUENCE_VERSION_DESCRIPTION = """
Get originally submitted data for a single accession version for subsequent editing and edit/revision.
"""

const val GET_SEQUENCES_DESCRIPTION = """
Retrieve a list of submitted accession versions along with their statuses, filtered by groups,
statuses and processing results. Counts are totals for the authorized groups and organism, independent
of status/result filters and pagination.
When no constraints are applied, the endpoint returns all sequences from all groups the user is a member of.
If a filter is applied for a group the user is not a member of, the endpoint will return an error.
Set includeReviewData=true to include processed metadata, annotations, file descriptors and revision
comparisons for processed, non-revocation entries. Sequence strings are never included. This mode requires
page >= 0 and size between 0 and 100. By default the lightweight response is unchanged.
"""

const val GET_REVIEW_DATA_DESCRIPTION = """
Retrieve one page of submitted accession versions with their statuses and the data needed to review
them, filtered by groups, statuses and processing results.
If no group filter is applied, entries from all groups the user is a member of are returned.
If a filter is applied for a group the user is not a member of, the endpoint returns an error.
Entries in status PROCESSED or APPROVED_FOR_RELEASE that are not revocations additionally carry their
processed metadata, errors, warnings, file descriptors and, for revisions, a comparison with the previous
version. Sequence strings are never included.
The response also contains status counts and processing result counts. These are totals for the
authorized groups and organism, independent of the status/result filters and pagination.
Requires page >= 0 and size between 0 and 100. Use size=0 to only retrieve the counts.
"""
const val APPROVE_PROCESSED_DATA_DESCRIPTION = """
Approve processed accession versions and set the status to 'APPROVED_FOR_RELEASE'.
This can only be done for accession versions in status 'PROCESSED' that the user is allowed to edit and
that don't have any processing errors.
"""

const val REVOKE_DESCRIPTION = """
Revoke existing sequence entry.
Creates a new revocation version and stages it for confirmation.
If successful, this returns the accessions, versions and status of the revocation versions.
If any of the given sequence entries do not exist, or do not have the latest version in status 'APPROVED_FOR_RELEASE',
or the latest version is itself a revocation, or the given user has no right to the sequence entry,
this will return an error and roll back the whole transaction.
"""

const val REVISE_RESPONSE_DESCRIPTION = """
Returns a list of accessions, versions and submissionIds of the submitted revised data.
The version will increase by one in respect to the original accession version.
"""

const val REVISED_METADATA_FILE_DESCRIPTION = """
A TSV (tab separated values) file containing the metadata of the revised data.
The first row must contain the column names. The column '$METADATA_ID_HEADER' is required and must be unique within the 
provided dataset. It is used to associate metadata to the sequences in the sequences fasta file.
Additionally, the column 'accession' is required and must match the accession of the original sequence entry.
"""

const val SUBMIT_DESCRIPTION = """
Submit new data as multipart/form-data.
The user submits data on behalf of a group that they must be a member of. After submission this data will be released 
to INSDC, by using this endpoint the user confirms they have not and will not submit this data independently to INSDC 
and they agree to Loculus handling the submission of this data to INSDC. Uploading this data independently to INSDC 
may cause data duplication.
"""

const val REVISE_DESCRIPTION = """
Submit revised data for new accession versions as multipart/form-data. The following rules apply:
 - Given sequence entries must exist (identified by the column 'accession' in the metadata file) 
 - The submitting user is member of the group that a sequence entry was initially submitted for.
 - The last accession version is in status  'APPROVED_FOR_RELEASE', i.e. revisable
 - The provided files contain only specified content
 
If any of above is not fulfilled, this will return an error and roll back the whole transaction.
"""

const val REVISE_METADATA_DESCRIPTION = """
Revise released sequence entries by changing only some metadata fields, as multipart/form-data.
The new version copies the base version's submitted data (sequences, files, submission id and every field
not in the patch) and overlays the patch. 'versionComment' is not copied: give it in the patch if wanted.
The same rules as for '/revise' apply, and the latest version must not be a revocation.
If any rule is not fulfilled, this returns an error and creates no version.
"""

const val METADATA_PATCH_FILE_DESCRIPTION = """
A TSV file with one row per accession to revise. Required column: 'accession'. Optional column: 'version', the
version to start from (default: the latest version). Every other column is a metadata field to change.
An empty cell leaves that field unchanged for that row; the value '<clear>' sets it to empty.
The columns 'id', 'submissionId', 'fastaIds' and 'files.*' are not allowed.
"""

const val SUBMIT_EXTERNAL_METADATA_DESCRIPTION = """
Update metadata of an existing accession with data from an external source with data as a stream of NDJSON.
The following rules apply:
 - Given sequence entries must exist (identified by the column 'accession' in the metadata file) 
 - The user is authorized to use this endpoint
 - The last accession version is in status  'APPROVED_FOR_RELEASE', i.e. can be released externally

This endpoint performs validation (type validation, missing/required fields) on the metadata.
If any of above is not fulfilled, this will return an error and roll back the whole transaction.
"""

const val DELETE_SEQUENCES_DESCRIPTION = """
Delete existing accession versions. 
If any of the given accession versions do not exist, or the user has no right to delete any of the accession versions 
or an accession version is in status 'APPROVED_FOR_RELEASE' or 'IN_PROCESSING', i.e. not deletable, this will return an error 
and roll back the whole transaction.
"""

const val GET_RELEASED_DATA_DESCRIPTION = """
Get released data as a stream of NDJSON.
This returns all accession versions that have the status 'APPROVED_FOR_RELEASE'. 
Optionally submit the etag received in previous request with If-None-Match
to only retrieve all released data if the database has changed since last request.
"""

const val GET_RELEASED_DATA_RESPONSE_DESCRIPTION = """
Releasable accession versions.
The schema is to be understood per line of the NDJSON stream.    
"""

const val GET_UNPROCESSED_METADATA_RESPONSE_DESCRIPTION = """
The unprocessed metadata of submission sequence versions as NDJSON where each line is a flat JSON object where the values
are all strings (or null).
"""

---
title: Revise sequences
---

Sequences can be corrected or updated after they have been submitted to Loculus. Submitting these changes ("revisions") will cause the [version](../../reference/glossary/#version) of the sequence to be incremented, and previous versions of the metadata and sequence data can always be accessed via previous version numbers.

The process of submitting revisions is very similar to original submission. The main difference is that you must provide an `accession` column in the metadata file, which contains the Loculus [accession number(s)](../../reference/glossary/#accession) assigned when the sequences were submitted originally.

## Downloading originally submitted data for revision

If you no longer have the original files you submitted, you can download them from Loculus. Note that Loculus stores your originally submitted data separately from the processed data shown on the website, so this download gives you the exact data you need for revisions.

1. Navigate to your group's **Released sequences** page
2. Filter or select specific sequences you want to revise
3. Click the **Download originally submitted data** button on the top-right.

This downloads a zip file containing:

- `metadata.tsv` - your original metadata with an `accession` column already included
- `sequences.fasta` - your original unaligned sequences (if the organism supports sequence files)

You can then edit these files as needed and resubmit them as a revision. The download is limited to 500 sequences at a time.

## Preparing the metadata file

The metadata file should include all the metadata fields that were originally included, **both** those that you wish to update and that should remain the same. (Not including a metadata column will set its value to 'empty'.)

The metadata file should only have rows of data for the sequences in the FASTA file. It needs to include an `accession` column, which includes the Loculus accessions assigned at initial submission. You should also include the `id` column, which will match the sequence ids in your FASTA file. (In the case of segmented organisms, the FASTA ids will additionally contain segment suffix, e.g. `_L` for segment L)

## Preparing the FASTA file

Create a FASTA file that contains only the sequences you'd like to revise, with whatever changes you'd like to make. There is no reason to edit the sequence names in the FASTA file, as long as they still match those in your metadata file.

Even if you are not revising the sequence, you must provide a FASTA file that matches the metadata file you are uploading. It should only contain the sequences that are in the metadata file (if this is fewer than your original submission), and does not otherwise need to be edited.

## Submitting the revision

To submit a revision, navigate to the `Submit` section of the Loculus website using the link in the top-right corner of the website. Select the correct organism if requested, or ensure you're submitting to the correct organism database via the drop-down on the top-left of the website.

Just as with an original submission, drag and drop (or select) the files where you have made the appropriate revisions. Click 'Upload' and proceed through the confirmation steps.

You will be directed to the same processing page as you're taken to during initial submission, where you can view the sequences and their changes before releasing them. Once released, these changes will appear in the database after a few minutes, with the version numbers incremented.

## Revising via the API

You can also submit revisions through the HTTP API. To do so you need to:

1. Identify the URL to the backend of the Loculus instance, see [Where are the APIs?](../../introduction/api-overview/#where-are-the-apis).
2. Retrieve an authentication JSON web token: see the [Authenticating via API guide](../authenticate-via-api/).
3. Send a POST request:
   - The API path to use is: `<Backend URL>/<organism>/revise`
   - The header should contain
     - `Authorization: Bearer <authentication-token>`
     - `Content-Type: multipart/form-data`
   - The request body should contain the metadata TSV file and the FASTA file with the keys `metadataFile` and `sequenceFile`. The metadata file must contain the `accession` and `id` columns described
     above.

Unlike an original submission, the request needs no group ID: the revision belongs to the group that submitted the original sequence, and you must be a member of that group. The latest version of every accession in the metadata file must have been approved for release. If any entry does not meet these conditions, the request returns an error and none of the revisions are created.

Below you can see an example of submitting a revision with cURL:

```
curl -X 'POST' \
  '<Backend URL>/<organism>/revise' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <authentication token>' \
  -H 'Content-Type: multipart/form-data' \
  -F 'metadataFile=@<metadata file name>' \
  -F 'sequenceFile=@<fasta file name>'
```

The response is a list with the `accession`, the new `version` (one higher than before) and the `submissionId` of every revised sequence. As with the website, the data will now be processed, and you will
have to approve the revision before it is released. You can see how to do this [here](../approve-submissions/).

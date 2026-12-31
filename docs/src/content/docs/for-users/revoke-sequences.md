---
title: Revoke sequences
---

Sequences can be revoked if they contain errors that cannot be corrected.

Note that revoking a sequence **does not delete it**. While it will not turn up in default searches, and will be clearly marked as revoked, it will still be publicly visible.

## How to revoke a sequence

Revocation can only be done by members of the group that originally submitted that sequence.

- Find the sequence you would like to revoke via searching the main database, or by viewing your submitted sequences.
  (Go to 'Submit' and 'View sequences').
- Scroll to the bottom of the sequence page and find the 'Revoke this sequence' button in the bottom-left corner.
- Confirm you want to revoke the sequence.

The sequence is now revoked.

## Revoking via the API

You can also revoke sequences through the HTTP API. You need the backend URL of the Loculus instance (see [Where are the APIs?](../../introduction/api-overview/#where-are-the-apis)) and an authentication token (see the [Authenticating via API guide](../authenticate-via-api/)).

Send a POST request to `<Backend URL>/<organism>/revoke` with the headers `Authorization: Bearer <authentication token>` and `Content-Type: application/json`, and a JSON body with the accessions to revoke and, optionally, a `versionComment` giving the reason:

```
curl -X 'POST' \
  '<Backend URL>/<organism>/revoke' \
  -H 'accept: application/json' \
  -H 'Authorization: Bearer <authentication token>' \
  -H 'Content-Type: application/json' \
  -d '{
  "accessions": ["<accession>", ...],
  "versionComment": "<reason for the revocation>"
}'
```

The latest version of every accession must have been approved for release and must not itself be a revocation, and you must be allowed to modify the sequence. If any accession does not meet these conditions, the request returns an error and none of the sequences are revoked.

The response is a list with the `accession`, the new `version` and the `submissionId` of every revocation. Unlike on the website, a revocation sent through the API is not released automatically: you have to approve it, as described in [Approve submissions](../approve-submissions/#api).

## How to restore a revoked sequence

A revoked sequence can be restored by adding a new version which is no longer marked as revoked.

- Find the revoked sequence you would like to restore by viewing your submitted sequences.
  (Go to 'Submit' and 'View sequences').
- Scroll to the bottom of the page for the revoked sequence and find the 'Restore this sequence' button in the bottom-left corner.
- Review the data, which is pre-filled from the latest version before the revocation, and submit it as you would a [revision](../revise-sequences/).
- Approve the new version to release it.

The sequence is now restored.

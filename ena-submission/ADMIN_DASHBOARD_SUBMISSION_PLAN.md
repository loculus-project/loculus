# Plan: trigger ENA deposition from the ENA dashboard

## Goal

Today a cronjob posts a JSON file with the sequences to submit to Slack. Someone reviews it and uploads it to [pathoplexus/ena-submission](https://github.com/pathoplexus/ena-submission/), which the ena-deposition pod polls.

We want to review these sequences on an ENA dashboard and send them to the pod directly, without the detour via Slack and GitHub.

## Overview

```mermaid
flowchart LR
    subgraph current [Current route, stays for now]
        cron[cronjob] --> slack[Slack] --> review[manual review] --> github[GitHub list]
    end
    subgraph new [New route]
        backend["backend<br/>GET /admin/get-ena-submission-candidates"] --> dashboard[ENA dashboard]
        dashboard -- "website server<br/>POST /admin/submit-to-ena" --> submit["ena-deposition pod<br/>POST /submit"]
    end
    github -- polled by pod --> table[(submission_table)]
    submit --> table
```

## Steps

### 1. Backend: list the candidates

`GET /admin/get-ena-submission-candidates?organism=&page=&size=`, for superusers and the `external_metadata_updater` service user (used by the cronjob).

Returns the latest released version of each accession that

- is open (including restricted entries whose restriction has expired),
- was not submitted by group 1 (INSDC ingest),
- is not a revocation,
- has no version-scoped external metadata from the `ena` updater (the pod sends empty metadata as soon as it picks up an entry, see step 2),
- is not on the suppression list on GitHub. The backend loads the list on every request from `enaSuppressedListUrl` (set by the Helm chart to the URL the pod uses). If the list can't be loaded, the endpoint returns an error rather than listing suppressed entries.

Entries where the submitter filled in ENA fields (e.g. a bioproject accession) are returned with `hasSubmitterProvidedEnaMetadata: true`, as this might be a user error. The cronjob reports them in a separate file. Accessions that ENA assigned to an earlier version do not count, otherwise every revision would be flagged.

The response is `{ totalCount, entries }`. `entries` has the same format as the GitHub list, so it can be sent to the pod as is.

The organism is required because the backend does not know which organisms are deposited to ENA.

### 2. ena-deposition pod: accept the candidates

`POST /submit` takes the same JSON as the GitHub list and adds the entries to `submission_table` with the same function (`upload_sequences`). Beforehand it does what the cronjob currently does when it creates the list:

- map the Loculus organism to the ENA organism,
- fill in the metadata fallback fields,
- skip suppressed accessions (again, as the endpoint also accepts entries that don't come from the backend).

For every new entry in `submission_table`, from either route, the pod sends empty version-scoped external metadata (`{}`) to the backend. This takes the entry off the list, usually within seconds. It is done by the existing loop that uploads external metadata, so it is retried if the backend is not available. The real accessions replace the empty metadata later.

Access: the pod's service is a `ClusterIP` without an ingress on servers, so the endpoint is only reachable from within the cluster. It has no authentication of its own. In local development the service is a `NodePort`.

### 3. ENA dashboard: show the candidates

A page at `/admin/ena-dashboard`, linked from the admin dashboard, with an organism selector and a paginated table. Entries with submitter-provided ENA fields are marked.

### 4. Send from the dashboard to the pod

Superusers select entries of a page and can edit their JSON (metadata and sequences) in a dialog before they submit it. The edits only go to ENA, the data in Loculus does not change.

The browser cannot reach the pod, but the website server runs in the cluster and can. The website has a server-side route, `POST /admin/submit-to-ena`, which takes the organism, page and (edited) entries and then

1. loads that page of candidates from the backend with the user's access token,
2. rejects the request if it contains an accession version that is not on that page,
3. sends the entries to `POST /submit` on the pod.

Step 1 is also the access check. The website only checks that a user is logged in, not that they are a superuser, and the pod has no authentication. The backend rejects the request for anyone who is not a superuser.

The dashboard also shows the status of the submissions: the server-side route `GET /admin/ena-submissions` gets them from `GET /submissions` on the pod. Here the access check is a call to `/admin/current-pipeline-versions`, which the backend also only allows for superusers.

The URL of the pod is `enaDepositionUrl` in the `serverSide` part of the website's runtime config. The Helm chart only sets it if ENA submission is enabled, otherwise the dashboard shows the candidates without the option to submit them. The backend does not have to know about the pod.

### 5. Switch over (later)

Once the dashboard is in use: stop polling GitHub. The cronjob can stay as a pure Slack notification, or be removed.

## Running both routes at the same time

The cronjob gets its sequences from the same backend endpoint, so Slack and the dashboard show the same list. It additionally removes entries that are already in `submission_table` and reports revocations, which it still determines from `get-released-data`.

This is safe: the pod skips every accession version that is already in `submission_table`, no matter which route added it.

## Known limitations

- **Resubmitting needs an extra step.** If an entry is deleted from `submission_table` to submit it again, it stays off the list until its row in `accession_version_external_metadata` is deleted too.
- **Entries that are in progress when this is deployed** and for which the pod has already sent a bioproject or biosample stay on the list until their run or assembly accessions arrive. Sending them again has no effect.
- **Edits are not carried over to revisions.** They are only stored in `submission_table`. The next version of the sequence comes from Loculus without them, so they have to be made again or fixed in Loculus.
- **Revocations are not on the list.** They are still only reported by the cronjob.

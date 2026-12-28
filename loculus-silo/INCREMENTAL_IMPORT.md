# Incremental SILO import: backend-computed diffs

Status: proof of concept, not reviewed. Uncommitted changes in the working tree.

## Summary

The backend works out which accessions changed since the importer's last read and sends only
those, with a cursor for the next read. The importer applies them to the latest SILO checkpoint
with the RhyDB Python bindings: it deletes every row of the changed accessions, appends the new
records and saves a new checkpoint. Neither side reads or processes the unchanged data.

This is an alternative to the per-record hash design (`feat/silo-importer-incremental`), where the
importer uploads a hash for every record and the backend reads and hashes every released entry on
each change. The importer side reuses that branch's RhyDB approach (`preprocess.py`).

Compared with hashes:

- **Backend work grows with the number of changes, not the number of records.** The diff reads
  only the changed accessions.
- **No upload that grows with the dataset.** The importer sends one short cursor.
- **Less importer state.** A cursor in memory, and the database checkpoint SILO keeps anyway.

The cost: every input to a released record needs a trigger, or the diff silently misses changes.
A backend test that compares applied diffs with `get-released-data`, plus the existing hard
refresh, guards against that.

No new infrastructure (Kafka, Redis): the change log is a Postgres table filled by triggers, next
to the existing `table_update_tracker` triggers.

## Backend

### Change log

Table `released_data_changes(id, organism, accession, xid, changed_at)`. Statement-level triggers
insert one row per changed accession:

| Source | When | Rows written |
|---|---|---|
| `sequence_entries` | insert/update/delete of a released row | that accession |
| `sequence_entries_preprocessed_data` | write for the organism's **current** pipeline version, on a released entry | that accession |
| `external_metadata` | insert/update/delete | that accession |
| `data_use_terms_table` | insert/update/delete | that accession |
| `groups_table` | update of `group_name` | every released accession of the group |
| Scheduled job, every 5 min | restricted data use terms reached `restricted_until` (no write happens otherwise) | that accession |

`xid` is `pg_current_xact_id()` of the writing transaction. Inserts into the change log also bump
`table_update_tracker`, so the released-data ETag changes when the expiry job writes rows.

### Expiry job

`RecordExpiredDataUseTermsTask` runs every 5 minutes. It writes change rows for released accessions
whose `restricted_until` is after `expiry_processed_until` and up to today, then sets
`expiry_processed_until` to today (single-row table `released_data_changes_state`). After the first
run of a day it finds nothing to do. The range query uses a new index on `restricted_until`.

Data use terms expire at midnight UTC. Until the job runs, a full download already shows OPEN while
the diff does not yet; the job catches up within 5 minutes.

### Granularity: whole accessions

The importer replaces **all rows of a changed accession**. This covers every derived field that
depends on other versions of the same accession (`versionStatus`, `earliestReleaseDate`, data use
terms) without special cases. A changed accession with no released version left is removed
(tombstone line).

### Cursor

Opaque to the importer: `v2:<pipelineVersion>:<configHash>:<xmin>`.

- `xmin` = `pg_snapshot_xmin(pg_current_snapshot())`, taken **before** the read. Every transaction
  with a lower xid has finished, so its changes were part of the read. The next read takes changes
  with `xid >= xmin`. A slow transaction that commits later cannot be skipped. Some changes are read
  twice, which is harmless because an accession is replaced as a whole.
- `pipelineVersion`, `configHash` (hash of the config that shapes released records): if either
  differs from the current value, the backend answers **410 Gone**.
- Clean-up: an hourly task deletes change rows older than 7 days and stores the highest deleted xid
  as `pruned_up_to`. A cursor with `xmin <= pruned_up_to` may miss deleted changes and gets 410.

### Endpoints

`GET /{organism}/get-released-data` (unchanged body) gets the header `x-changes-cursor`.

`GET /{organism}/get-released-data-changes?since=<cursor>&compression=zstd`

| Response | Meaning |
|---|---|
| 304 | `If-None-Match` matches the ETag of `get-released-data` |
| 200 | NDJSON: every released version of each changed accession (format of `get-released-data`), then `{"removedAccession": "<accession>"}` per changed accession without a released version. Headers: `x-changes-cursor`, `x-total-records` (all released records, for validation), `ETag` |
| 400 | cursor cannot be parsed |
| 410 | other pipeline version or config, or changes since the cursor were deleted: download everything |

## Importer

1. No cursor, or hard refresh due: full `get-released-data` and full RhyDB preprocessing; keep
   `x-changes-cursor`.
2. Otherwise `get-released-data-changes?since=<cursor>` with `If-None-Match`. 304: done.
3. 404 (old backend), 410, or a response without `x-changes-cursor` or `x-total-records`: full
   download without ETag, full rebuild.
4. 200 with no lines: move the cursor and ETag, no SILO run.
5. A changed record with a new hierarchical filter value: full rebuild, since lineage definitions
   can only change in a rebuild.
6. Otherwise separate the `removedAccession` lines from the records (`incremental.py`), transform
   the records with the same steps as a full download (`download_release` handles both), and run
   `python -m silo_import.preprocess` with the changes. It loads the latest checkpoint, runs
   `delete(data, where := in(accession, {...}))` for the accessions of the records and the removed
   ones, so revocations and deletions need no rebuild, appends the records, checks the row count against
   `x-total-records` and only then saves a new checkpoint. On any failure nothing is saved, and the
   next cycle rebuilds in full.

Full preprocessing now also uses RhyDB instead of the `silo` binary. RhyDB writes SILO 0.17
checkpoints, so this needs SILO 0.17.6 and LAPIS 0.9.3; both are bumped here, as on the bindings
branch. The Helm value `siloImport.incremental` (default `false`) sets `SILO_IMPORT_INCREMENTAL`.

## What can change a released record, and how each is caught

| Derived field / input | Caught by |
|---|---|
| New version released, revocation (`versionStatus` of older versions) | `sequence_entries` trigger, accession-level |
| `earliestReleaseDate` (uses previous versions and external fields) | accession-level replacement + `external_metadata` trigger |
| External metadata (e.g. INSDC accessions) | `external_metadata` trigger |
| Data use terms changed by a user | `data_use_terms_table` trigger |
| Data use terms expire, `dataBecameOpenAt` | expiry job |
| Group renamed | `groups_table` trigger |
| Pipeline version switch | cursor → 410 |
| Backend config (URLs, schema, earliest release date config, files) | cursor → 410 |

## Implementation

| Part | Files |
|---|---|
| Migration | `backend/.../db/migration/V1.42__add_released_data_changes.sql` |
| Backend | `ReleasedDataChangesService.kt`, `ReleasedDataChangesCleanUpTask.kt` (clean-up and expiry tasks), endpoint in `SubmissionController.kt`, `ReleasedDataModel.kt`, accession filter in `SubmissionDatabaseService.kt`, header, access rule, metrics |
| Backend tests | `GetReleasedDataChangesEndpointTest.kt`, client method, test DB reset |
| Importer | `preprocess.py` (RhyDB), `instruct_silo.py`, `incremental.py`, `download_manager.py`, `runner.py`, `config.py`, `paths.py`, `errors.py`, `pyproject.toml`, `Dockerfile`, `README.md` |
| Importer tests | `tests/test_incremental.py`, `tests/test_instruct_silo.py` |
| Deployment | `values.yaml`, `values.schema.json`, `silo-deployment.yaml`, `lapis-deployment.yaml`, `.github/dependabot.yml` |

Tests:

- Backend: 12 tests. A mirror of the data (full download plus applied diffs) must equal a fresh
  `get-released-data` after a revision, a data use terms change, a group rename, a revocation, and
  an expiry once the job ran. The tests also cover: no rows from other organisms, 304 on a matching
  ETag, 400 on a bad cursor, 410 on another pipeline version or config, and 410 only when the
  clean-up deleted changes the cursor needs.
- Importer: 32 tests. Two use a real RhyDB database: an incremental update gives the same database
  as a full rebuild, and an update with the wrong row count saves no checkpoint.

Run them:

- Backend: `./gradlew test --tests '*GetReleasedDataChanges*'` (needs Docker)
- Importer: `pytest` (needs `rhydb==0.17.6`, `legacy-ndjson-transformer` and `zstd`)

## Risks and open questions

- A new input to released data without a trigger causes silent drift until the next hard refresh.
  The comparison test is the main guard.
- `getLatestVersions` / `getLatestRevocationVersions` still run over the whole organism (accession
  and version only). They could be restricted to the changed accessions.
- A group rename writes one change row per released accession of the group (rare).
- The `delete(... in(accession, {...}))` query lists every changed accession in one query string.
  Fine for normal batches; a very large batch (e.g. a group rename) might need chunking.
- The SILO 0.17 / LAPIS 0.9 bump is shared with `refactor/silo-importer-python-bindings`; the two
  should land together or in order.

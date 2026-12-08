-- Change log for incremental exports of released data (get-released-data-changes).
--
-- Every write that can change what get-released-data returns for an accession inserts
-- a row (organism, accession) here, via statement-level triggers. Changes are tracked
-- per accession, not per accession version: consumers replace all rows of a changed
-- accession, which covers derived fields that depend on other versions of the same
-- accession (versionStatus, earliestReleaseDate, data use terms).
--
-- xid is the id of the writing transaction. Readers take
-- pg_snapshot_xmin(pg_current_snapshot()) as their cursor and on the next read select
-- rows with xid >= cursor. Every transaction below the snapshot's xmin has finished, so
-- unlike a plain sequence number this cannot skip a slow transaction that commits a
-- lower id after the reader has moved on.
--
-- Restricted data use terms that expire write nothing. ReleasedDataChangesService
-- writes change rows for them with a scheduled job, keeping its progress in
-- released_data_changes_state.
--
-- Not covered here, handled by the cursor instead:
--   * a switch of the current processing pipeline version (changes every record)
--   * backend config changes

CREATE TABLE released_data_changes (
    id BIGSERIAL PRIMARY KEY,
    organism TEXT NOT NULL,
    accession TEXT NOT NULL,
    xid XID8 NOT NULL DEFAULT pg_current_xact_id(),
    changed_at TIMESTAMP NOT NULL DEFAULT timezone('UTC', CURRENT_TIMESTAMP)
);

CREATE INDEX released_data_changes_organism_xid_idx ON released_data_changes (organism, xid);
CREATE INDEX released_data_changes_changed_at_idx ON released_data_changes (changed_at);

-- A new change row changes the released-data ETag of its organism, so that consumers
-- polling with If-None-Match see changes written by the expiry job.
CREATE TRIGGER update_tracker_trigger_ins
AFTER INSERT ON released_data_changes
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION update_sequence_entries_tracker();

-- Single row.
--   expiry_processed_until: data use terms with restricted_until up to this date have
--     been written to the change log as expired.
--   pruned_up_to: highest xid of the change rows deleted by the cleanup. Cursors with
--     xmin <= pruned_up_to may miss deleted changes and are rejected.
CREATE TABLE released_data_changes_state (
    id BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    expiry_processed_until DATE NOT NULL,
    pruned_up_to XID8 NOT NULL DEFAULT '0'
);

INSERT INTO released_data_changes_state (expiry_processed_until)
VALUES (timezone('UTC', CURRENT_TIMESTAMP)::date);

CREATE INDEX data_use_terms_table_restricted_until_idx ON data_use_terms_table (restricted_until);

-- sequence_entries: only released rows matter. Revisions are inserted unreleased and
-- show up here when approval sets released_at.
CREATE FUNCTION log_released_data_change_sequence_entries()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO released_data_changes (organism, accession)
    SELECT DISTINCT cr.organism, cr.accession
    FROM changed_rows cr
    WHERE cr.released_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER released_data_changes_trigger_ins
AFTER INSERT ON sequence_entries
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_sequence_entries();

CREATE TRIGGER released_data_changes_trigger_upd
AFTER UPDATE ON sequence_entries
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_sequence_entries();

CREATE TRIGGER released_data_changes_trigger_del
AFTER DELETE ON sequence_entries
REFERENCING OLD TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_sequence_entries();

-- Preprocessed data: only rows of the organism's current pipeline version are released.
-- Reprocessing with a not yet current pipeline version is ignored; the switch itself
-- invalidates every cursor.
CREATE FUNCTION log_released_data_change_preprocessed_data()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO released_data_changes (organism, accession)
    SELECT DISTINCT se.organism, se.accession
    FROM changed_rows cr
    JOIN sequence_entries se
      ON se.accession = cr.accession AND se.version = cr.version
    JOIN current_processing_pipeline cpp
      ON cpp.organism = se.organism AND cpp.version = cr.pipeline_version
    WHERE se.released_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER released_data_changes_trigger_ins
AFTER INSERT ON sequence_entries_preprocessed_data
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_preprocessed_data();

CREATE TRIGGER released_data_changes_trigger_upd
AFTER UPDATE ON sequence_entries_preprocessed_data
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_preprocessed_data();

CREATE TRIGGER released_data_changes_trigger_del
AFTER DELETE ON sequence_entries_preprocessed_data
REFERENCING OLD TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_preprocessed_data();

-- External metadata (joined into the released metadata, and an input of earliestReleaseDate).
CREATE FUNCTION log_released_data_change_external_metadata()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO released_data_changes (organism, accession)
    SELECT DISTINCT se.organism, se.accession
    FROM changed_rows cr
    JOIN sequence_entries se
      ON se.accession = cr.accession AND se.version = cr.version
    WHERE se.released_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER released_data_changes_trigger_ins
AFTER INSERT ON external_metadata
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_external_metadata();

CREATE TRIGGER released_data_changes_trigger_upd
AFTER UPDATE ON external_metadata
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_external_metadata();

CREATE TRIGGER released_data_changes_trigger_del
AFTER DELETE ON external_metadata
REFERENCING OLD TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_external_metadata();

-- Data use terms are per accession and apply to all of its versions.
CREATE FUNCTION log_released_data_change_data_use_terms()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO released_data_changes (organism, accession)
    SELECT DISTINCT se.organism, se.accession
    FROM changed_rows cr
    JOIN sequence_entries se
      ON se.accession = cr.accession
    WHERE se.released_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER released_data_changes_trigger_ins
AFTER INSERT ON data_use_terms_table
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_data_use_terms();

CREATE TRIGGER released_data_changes_trigger_upd
AFTER UPDATE ON data_use_terms_table
REFERENCING NEW TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_data_use_terms();

CREATE TRIGGER released_data_changes_trigger_del
AFTER DELETE ON data_use_terms_table
REFERENCING OLD TABLE AS changed_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_data_use_terms();

-- groupName is part of every released record of the group. Renames are rare, so writing
-- one row per released accession of the group is acceptable.
CREATE FUNCTION log_released_data_change_groups()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO released_data_changes (organism, accession)
    SELECT DISTINCT se.organism, se.accession
    FROM new_rows n
    JOIN old_rows o ON o.group_id = n.group_id
    JOIN sequence_entries se ON se.group_id = n.group_id
    WHERE n.group_name IS DISTINCT FROM o.group_name
      AND se.released_at IS NOT NULL;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER released_data_changes_trigger_upd
AFTER UPDATE ON groups_table
REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
FOR EACH STATEMENT EXECUTE FUNCTION log_released_data_change_groups();

-- Query engine (see org.loculus.backend.query.QueryEngineService).
--
-- released_data_changes: the accessions whose released data may have changed, filled by the triggers below and
-- emptied by the backend replica that projects them.
create table released_data_changes (
    organism text not null,
    accession text not null,
    primary key (organism, accession)
);

-- query_accessions: per accession, its released versions as the query engine holds them in memory (an empty array
-- once none is released). seq grows with every change, so replicas follow it by reading seq > the last one they saw.
create sequence query_seq;
create table query_accessions (
    organism text not null,
    accession text not null,
    seq bigint not null,
    rows jsonb not null,
    primary key (organism, accession)
);
create index query_accessions_organism_seq_idx on query_accessions (organism, seq);

-- per organism: what the projection was computed for (a different one starts it again) and the last full sweep
create table query_state (
    organism text primary key,
    config_hash text not null,
    swept_on date
);

-- Statement-level triggers, so that bulk writes append once per accession, not once per row.

create function released_data_changes_from_sequence_entries() returns trigger as $$
begin
    insert into released_data_changes (organism, accession)
    select distinct organism, accession from changed_rows where released_at is not null
    on conflict do nothing;
    return null;
end;
$$ language plpgsql;

create trigger released_data_changes_insert after insert on sequence_entries
referencing new table as changed_rows for each statement execute function released_data_changes_from_sequence_entries();
create trigger released_data_changes_update after update on sequence_entries
referencing new table as changed_rows for each statement execute function released_data_changes_from_sequence_entries();
create trigger released_data_changes_delete after delete on sequence_entries
referencing old table as changed_rows for each statement execute function released_data_changes_from_sequence_entries();

-- released accessions among the changed rows of a table with an accession column
create function released_data_changes_by_accession() returns trigger as $$
begin
    insert into released_data_changes (organism, accession)
    select distinct se.organism, se.accession
    from (select distinct accession from changed_rows) cr
    join sequence_entries se on se.accession = cr.accession
    where se.released_at is not null
    on conflict do nothing;
    return null;
end;
$$ language plpgsql;

create trigger released_data_changes_insert after insert on external_metadata
referencing new table as changed_rows for each statement execute function released_data_changes_by_accession();
create trigger released_data_changes_update after update on external_metadata
referencing new table as changed_rows for each statement execute function released_data_changes_by_accession();
create trigger released_data_changes_delete after delete on external_metadata
referencing old table as changed_rows for each statement execute function released_data_changes_by_accession();
create trigger released_data_changes_insert after insert on data_use_terms_table
referencing new table as changed_rows for each statement execute function released_data_changes_by_accession();

-- processed data is only released data for the current pipeline version: reprocessing with a new version in the
-- background changes nothing until the switch below
create function released_data_changes_from_preprocessed_data() returns trigger as $$
begin
    insert into released_data_changes (organism, accession)
    select distinct se.organism, se.accession
    from (select distinct accession, version, pipeline_version from changed_rows) cr
    join sequence_entries se on se.accession = cr.accession and se.version = cr.version
    join current_processing_pipeline cpp on cpp.organism = se.organism and cpp.version = cr.pipeline_version
    where se.released_at is not null
    on conflict do nothing;
    return null;
end;
$$ language plpgsql;

create trigger released_data_changes_insert after insert on sequence_entries_preprocessed_data
referencing new table as changed_rows for each statement execute function released_data_changes_from_preprocessed_data();
create trigger released_data_changes_update after update on sequence_entries_preprocessed_data
referencing new table as changed_rows for each statement execute function released_data_changes_from_preprocessed_data();

-- a new pipeline version changes every released accession of the organism; a renamed group every one of the group
create function released_data_changes_from_pipeline() returns trigger as $$
begin
    insert into released_data_changes (organism, accession)
    select distinct se.organism, se.accession
    from sequence_entries se
    where se.organism in (select organism from changed_rows) and se.released_at is not null
    on conflict do nothing;
    return null;
end;
$$ language plpgsql;

create trigger released_data_changes_insert after insert on current_processing_pipeline
referencing new table as changed_rows for each statement execute function released_data_changes_from_pipeline();
create trigger released_data_changes_update after update on current_processing_pipeline
referencing new table as changed_rows for each statement execute function released_data_changes_from_pipeline();

create function released_data_changes_from_group_rename() returns trigger as $$
begin
    insert into released_data_changes (organism, accession)
    select distinct se.organism, se.accession
    from sequence_entries se
    where se.group_id = new.group_id and se.released_at is not null
    on conflict do nothing;
    return null;
end;
$$ language plpgsql;

create trigger released_data_changes_update after update on groups_table
for each row when (old.group_name is distinct from new.group_name)
execute function released_data_changes_from_group_rename();

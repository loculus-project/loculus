-- Distinguish bioprojects, biosamples and raw reads provided by submitters from those created by us.
-- Only entries created by us have an ena_submission_accession (raw reads: erx_accession) in their result.
ALTER TABLE project_table ADD submitter_provided boolean NOT NULL DEFAULT false;
ALTER TABLE sample_table ADD submitter_provided boolean NOT NULL DEFAULT false;
ALTER TABLE raw_reads_table ADD submitter_provided boolean NOT NULL DEFAULT false;

UPDATE project_table
SET submitter_provided = true
WHERE result ? 'bioproject_accession' AND NOT result ? 'ena_submission_accession';

UPDATE sample_table
SET submitter_provided = true
WHERE result ? 'biosample_accession' AND NOT result ? 'ena_submission_accession';

UPDATE raw_reads_table
SET submitter_provided = true
WHERE result ? 'run_accession' AND NOT result ? 'erx_accession';

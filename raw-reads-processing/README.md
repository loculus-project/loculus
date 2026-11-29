# Raw Reads Processing Service

## Local development

Create an activate the micromamba environment using:

```sh
micromamba create -f environment.yml
micromamba activate loculus-raw-reads-processing
pip install -e .
```

Download validation jar using:

```sh
curl -L -o readtools.jar \
  https://github.com/loculus-project/readtools/releases/download/v1.0.0/readtools-2.15.1-all.jar
```

## Testing

```sh
pytest
```

You can skip tests requiring `readtools` and `deacon` with:

```sh
pytest --skip-missing-deps
```


## How to configure the service

Preprocessing is currently configured to send raw read files to the `rawReadsProcessingService` and requires the `values.yaml` to contain:

```yaml
disableRawReadsProcessingService: false
rawReadsProcessingService:
  raw_reads_processing_service_url: http://loculus-raw-reads-processing:5000
```

Preprocessing receives original-data from the backend, the backend creates read-only presigned file URLs and the preprocessing service sends these on to the raw-reads-processing service.

## What this service does

The raw reads processing service is a small FastAPI app (`raw_reads_processing.api`) with one endpoint:
`POST /process-files` (`raw_reads_processing.functions.validate_raw_reads_submission`).

It receives a `RequestWithFiles` payload:

```json
{
  "files": [{fileId: <fileId>, name: <fileName>, url: <fileURL>}],
  "accessionVersion": <str>
}
```

The service downloads the files and validates their structure. The service responds with a

```json
{
  "errors": [{fileNames: [<fileName>, ...], message: <str>}],
}
```

Raw reads submissions go through `validate_raw_reads_submission`, which checks:

1. **Format validation** (`raw_reads_processing.file_format_validation`) — is the submission well-formed, gzip-compressed FASTQ?
2. **Human Host Contamination** (`raw_reads_processing.deacon`) - run deacon to confirm that the submission does not contain human reads (thresholds and parameters used by deacon are defined below).

## Raw reads format validation

Only gzip-compressed FASTQ is accepted (`ACCEPTED_FASTQ_EXTENSIONS`: `.fastq.gz` and
`.fq.gz`, matched case-insensitively). If the file extension is not supported the function
errors early.

Once files are downloaded, `validate_compression` checks that the contents really are gzip,
compressed exactly once.

They are then validated using ENA's own validator,
[readtools](https://github.com/loculus-project/readtools), which checks structural/content
correctness (valid headers, IUPAC bases, matching sequence/quality lengths, etc.) and rejects
truly duplicate read names within a single file:

```sh
READTOOLS_JAR=readtools.jar java -jar readtools.jar read1.fastq.gz [read2.fastq.gz] --format FASTQ
```
## Validate sequences have been dehosted (deacon)

Files that pass format validation are screened for human host reads with
[deacon](https://github.com/bede/deacon), run against a custom index that we generate (see details below).
We compare the results against two configured thresholds:

- `deacon_max_host_reads_proportion` — proportion of reads mapping to the host genome
- `deacon_max_host_bp` — absolute number of host base pairs

Exceeding either threshold is a hard error (`DEACON_ERROR_PROMPT`). The error states the measured
values and which threshold was exceeded. Set `host_read_removal_docs_url` (under
`rawReadsProcessingService.rawReadsProcessingConfig` in the Helm values) to add a link to
instructions for removing host reads.

The index is expected at `/data/deacon.idx` by default; set `DEACON_INDEX_PATH` to point at a
different location, e.g. for local development:

```sh
DEACON_INDEX_PATH=./deacon.idx
```

## Deacon index

We use a custom deacon index from https://objectstorage.uk-london-1.oraclecloud.com/n/lrbvkel2wjot/b/human-genome-bucket/o/deacon/misc/panhuman-1.k31w15c8.idx.

It uses deacon's default panhuman-1.k31w15c8 index (which excludes k-mers occurring in refSeq virus sequences) with a complexity filter of kdust 0.8.
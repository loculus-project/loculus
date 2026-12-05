import * as fflate from 'fflate';
import * as fzstd from 'fzstd';
import Papa from 'papaparse';

import { ACCESSION_FIELD, FASTA_IDS_FIELD, SUBMISSION_ID_INPUT_FIELD } from '../../../settings.ts';
import type { MetadataType } from '../../../types/config.ts';
import type { InputField } from '../../../types/config.ts';
import stringSimilarity from '../../../utils/stringSimilarity.ts';
import { groupIssues, type IssueGroup, type IssueItem } from '../../ReviewPage/groupProcessingIssues.ts';

/*
 * Checks a metadata file and a sequence file in the browser before upload, and reports every problem at once.
 * Every rule is driven by the organism's input fields; the messages follow the wording of the backend and of
 * preprocessing, so that a problem looks the same here and on the review page.
 * Checks that need the pipeline (taxonomy, alignment, regex arguments, `requiredWhen`, derived fields) are not done here.
 */

export type PreflightField = InputField & { metadataType?: MetadataType };

/** What an issue is about: a row of the metadata file (header is row 1), a column, a FASTA ID or a whole file. */
export type PreflightEntry = { kind: 'row' | 'column' | 'fastaId' | 'file'; row: number; id: string };

export type PreflightIssue = IssueItem<PreflightEntry>;

export type PreflightInput = {
    fields: PreflightField[];
    metadataText: string;
    /** The sequence file as uploaded; undefined if the organism takes no sequences or none was picked yet. */
    sequenceFile?: { name: string; bytes: Uint8Array };
    maxSequencesPerEntry: number;
    action: 'submit' | 'revise';
    now?: Date;
};

export type PreflightResult = {
    rowCount: number;
    sequenceCount: number | undefined;
    issues: PreflightIssue[];
    groups: IssueGroup<PreflightEntry>[];
};

const SUBMISSION_ID_ALTERNATE = 'submissionId';
const FILE: PreflightEntry = { kind: 'file', row: 0, id: 'file' };
const SHOWN_OPTIONS = 12;
const SIMILARITY_THRESHOLD = 0.5;

export function preflightEntryKey(entry: PreflightEntry) {
    return `${entry.kind}:${entry.row}:${entry.id}`;
}

export function runPreflight(input: PreflightInput): PreflightResult {
    const issues: PreflightIssue[] = [];
    const metadata = checkMetadata(input, issues);
    let sequenceCount: number | undefined;
    if (input.sequenceFile !== undefined && metadata !== undefined) {
        sequenceCount = checkSequences(input.sequenceFile, metadata, input.maxSequencesPerEntry, issues);
    }
    return {
        rowCount: metadata?.rows.length ?? 0,
        sequenceCount,
        issues,
        groups: groupIssues(issues, preflightEntryKey),
    };
}

type ParsedMetadata = {
    rows: { entry: PreflightEntry; fastaIds: string[] }[];
    hasFastaIdsColumn: boolean;
};

function closest(value: string, candidates: string[]): string | undefined {
    let best: [string, number] | undefined;
    for (const candidate of candidates) {
        // A value that is a whole word of an option ('MiSeq' in 'Illumina MiSeq') is a likely match even if short
        const isWordOf = ` ${standardizeOption(candidate)} `.includes(` ${standardizeOption(value)} `);
        const score = Math.max(stringSimilarity(value, candidate), isWordOf ? 0.75 : 0);
        if (best === undefined || score > best[1]) best = [candidate, score];
    }
    return best !== undefined && best[1] >= SIMILARITY_THRESHOLD ? best[0] : undefined;
}

/** Same normalisation as `standardize_option` in preprocessing: case-insensitive, whitespace collapsed. */
function standardizeOption(option: string) {
    return option.toLowerCase().split(/\s+/).filter(Boolean).join(' ');
}

function checkMetadata(input: PreflightInput, issues: PreflightIssue[]): ParsedMetadata | undefined {
    const parsed = Papa.parse<string[]>(input.metadataText, { delimiter: '\t', skipEmptyLines: 'greedy' });
    const header = parsed.data.at(0);
    const dataRows = parsed.data.slice(1);
    if (header === undefined || header.length === 0) {
        issues.push({ entry: FILE, severity: 'error', fields: [], message: 'The metadata file is empty.' });
        return undefined;
    }
    const headers = header.map((h) => h.trim());

    const seenHeaders = new Set<string>();
    for (const name of headers) {
        if (seenHeaders.has(name)) {
            issues.push({
                entry: { kind: 'column', row: 0, id: name },
                severity: 'error',
                fields: ['metadata file'],
                message: `The metadata file contains the column '${name}' more than once.`,
            });
        }
        seenHeaders.add(name);
    }

    const idHeaders = [SUBMISSION_ID_INPUT_FIELD, SUBMISSION_ID_ALTERNATE].filter((h) => seenHeaders.has(h));
    if (idHeaders.length === 0) {
        issues.push({
            entry: FILE,
            severity: 'error',
            fields: [SUBMISSION_ID_INPUT_FIELD],
            message: `The metadata file does not contain either header '${SUBMISSION_ID_INPUT_FIELD}' or '${SUBMISSION_ID_ALTERNATE}'.`,
            hint: idHeaderHint(headers),
        });
    } else if (idHeaders.length > 1) {
        issues.push({
            entry: FILE,
            severity: 'error',
            fields: [SUBMISSION_ID_INPUT_FIELD],
            message: `The metadata file contains both '${SUBMISSION_ID_INPUT_FIELD}' and '${SUBMISSION_ID_ALTERNATE}'. Only one is allowed.`,
        });
    }
    const idIndex = idHeaders.length === 0 ? -1 : headers.indexOf(idHeaders[0]);

    const fieldsByName = new Map(input.fields.map((field) => [field.name, field]));
    const knownColumns = new Set([...fieldsByName.keys(), SUBMISSION_ID_ALTERNATE]);
    if (input.action === 'revise') knownColumns.add(ACCESSION_FIELD);
    const unknownColumns = headers.filter((h) => !knownColumns.has(h) && !h.startsWith('files.'));
    const candidateNames = input.fields.flatMap((field) => [field.name, field.displayName ?? field.name]);
    for (const name of unknownColumns) {
        const match = closest(name, candidateNames);
        const target =
            match === undefined ? undefined : input.fields.find((f) => f.name === match || f.displayName === match);
        issues.push({
            entry: { kind: 'column', row: 0, id: name },
            severity: 'warning',
            fields: ['metadata file'],
            message: `Column '${name}' is not a metadata field of this organism, so its values will not be used.`,
            values: [name],
            ...(target !== undefined && target.name !== name ? { suggestions: { [name]: target.name } } : {}),
        });
    }

    const hasFastaIdsColumn = seenHeaders.has(FASTA_IDS_FIELD);
    const missingRequired = input.fields.filter(
        (field) =>
            field.required === true &&
            field.name !== SUBMISSION_ID_INPUT_FIELD &&
            !(field.name === ACCESSION_FIELD && input.action === 'submit') &&
            !seenHeaders.has(field.name),
    );
    const missingRequiredNames = new Set(missingRequired.map((f) => f.name));

    const columnChecks = headers.map((name, index) => ({ index, field: fieldsByName.get(name) }));
    const now = input.now ?? new Date();
    const seenIds = new Map<string, number>();
    const rows: ParsedMetadata['rows'] = [];

    dataRows.forEach((cells, dataIndex) => {
        const row = dataIndex + 2;
        const id = idIndex >= 0 ? (cells[idIndex] ?? '').trim() : '';
        const entry: PreflightEntry = { kind: 'row', row, id: id === '' ? `row ${row}` : id };

        if (cells.length !== headers.length) {
            issues.push({
                entry,
                severity: 'error',
                fields: [],
                message: `Row has ${cells.length} fields, but the header has ${headers.length}. Check for missing or extra tabs.`,
                values: [],
            });
        }

        if (idIndex >= 0) {
            if (id === '') {
                issues.push({
                    entry,
                    severity: 'error',
                    fields: [SUBMISSION_ID_INPUT_FIELD],
                    message: 'The ID is empty.',
                });
            } else {
                const firstRow = seenIds.get(id);
                if (firstRow !== undefined) {
                    issues.push({
                        entry,
                        severity: 'error',
                        fields: [SUBMISSION_ID_INPUT_FIELD],
                        message: `Metadata file contains at least one duplicate submissionId: '${id}'.`,
                    });
                } else {
                    seenIds.set(id, row);
                }
                if (/\s/.test(id) && !hasFastaIdsColumn) {
                    issues.push({
                        entry,
                        severity: 'error',
                        fields: [SUBMISSION_ID_INPUT_FIELD],
                        message: `ID '${id}' contains whitespace, so it can never match a FASTA header (the FASTA ID ends at the first space).`,
                    });
                }
            }
        }

        for (const field of missingRequired) {
            issues.push({
                entry,
                severity: 'error',
                fields: [field.name],
                message: `Metadata field \`${field.name}\` is required.`,
                hint: `The column '${field.name}' is missing from the file.`,
                values: [],
            });
        }

        for (const { index, field } of columnChecks) {
            if (field === undefined) continue;
            const value = (cells[index] ?? '').trim();
            checkValue(field, value, entry, now, issues, missingRequiredNames);
        }

        const fastaIds = hasFastaIdsColumn
            ? (cells[headers.indexOf(FASTA_IDS_FIELD)] ?? '').split(/\s+/).filter(Boolean)
            : id === ''
              ? []
              : [id];
        rows.push({ entry, fastaIds });
    });

    if (dataRows.length === 0) {
        issues.push({ entry: FILE, severity: 'error', fields: [], message: 'The metadata file has no rows.' });
    }

    return { rows, hasFastaIdsColumn };
}

function idHeaderHint(headers: string[]) {
    const match = closest(SUBMISSION_ID_INPUT_FIELD, headers) ?? closest(SUBMISSION_ID_ALTERNATE, headers);
    return match === undefined
        ? undefined
        : `Did you mean to name the column '${match}' '${SUBMISSION_ID_INPUT_FIELD}'?`;
}

const PARTIAL_ISO_DATE = /^(\d{4})(?:-(\d{2})(?:-(\d{2}))?)?$/;

function checkValue(
    field: PreflightField,
    value: string,
    entry: PreflightEntry,
    now: Date,
    issues: PreflightIssue[],
    missingRequired: Set<string>,
) {
    const fields = [field.name];
    if (value === '') {
        if (field.required === true && !missingRequired.has(field.name) && field.name !== SUBMISSION_ID_INPUT_FIELD) {
            issues.push({
                entry,
                severity: 'error',
                fields,
                message: `Metadata field \`${field.name}\` is required.`,
                values: [],
            });
        }
        return;
    }

    if (field.options !== undefined && field.options.length > 0) {
        const optionNames = field.options.map((option) => option.name);
        const accepted = new Set(optionNames.map(standardizeOption));
        if (!accepted.has(standardizeOption(value))) {
            const suggestion = closest(value, optionNames);
            issues.push({
                entry,
                severity: 'error',
                fields,
                message: `Metadata field ${field.name}:'${value}' - not in list of accepted options.`,
                hint:
                    `Accepted (case does not matter): ${optionNames.slice(0, SHOWN_OPTIONS).join(', ')}` +
                    (optionNames.length > SHOWN_OPTIONS ? `, and ${optionNames.length - SHOWN_OPTIONS} more.` : '.'),
                ...(suggestion !== undefined ? { suggestions: { [value]: suggestion } } : {}),
            });
        }
        return;
    }

    // inputType comes from the preprocessing function; the output type is the fallback for configs without it
    switch (field.inputType ?? field.metadataType) {
        case 'date':
            checkDate(field.name, value, entry, now, issues);
            return;
        case 'int':
            if (!/^[+-]?\d+$/.test(value)) {
                issues.push({
                    entry,
                    severity: 'error',
                    fields,
                    message: `Invalid int value: ${value} for field ${field.name}.`,
                    values: [value],
                    hint: 'Use a whole number without units, e.g. 42.',
                });
            }
            return;
        case 'float':
            // Python's float() in preprocessing also accepts nan and inf
            if (Number.isNaN(Number(value)) && !/^[+-]?(nan|inf|infinity)$/i.test(value)) {
                issues.push({
                    entry,
                    severity: 'error',
                    fields,
                    message: `Invalid float value: ${value} for field ${field.name}.`,
                    values: [value],
                    hint: 'Use a number with a dot as decimal separator and without units, e.g. 12.5.',
                });
            }
            return;
        case 'boolean':
            if (!['true', 'false'].includes(value.toLowerCase())) {
                issues.push({
                    entry,
                    severity: 'error',
                    fields,
                    message: `Invalid boolean value: ${value} for field ${field.name}.`,
                    values: [value],
                    hint: "Use 'true' or 'false'.",
                });
            }
            return;
        default:
            return;
    }
}

function checkDate(fieldName: string, value: string, entry: PreflightEntry, now: Date, issues: PreflightIssue[]) {
    const match = PARTIAL_ISO_DATE.exec(value);
    const [year, month, day] = [match?.[1], match?.at(2), match?.at(3)];
    const valid =
        year !== undefined &&
        (month === undefined || (Number(month) >= 1 && Number(month) <= 12)) &&
        (day === undefined || isCalendarDay(Number(year), Number(month), Number(day)));
    if (!valid) {
        issues.push({
            entry,
            severity: 'error',
            fields: [fieldName],
            message: `Metadata field ${fieldName}: Date format is not recognized.`,
            values: [value],
            hint: 'Use YYYY-MM-DD, or YYYY-MM or YYYY if the day or month is not known.',
            ...(isoSuggestion(value) !== undefined ? { suggestions: { [value]: isoSuggestion(value)! } } : {}),
        });
        return;
    }
    const lowerBound = new Date(Date.UTC(Number(year), Number(month ?? 1) - 1, Number(day ?? 1)));
    if (lowerBound > now) {
        issues.push({
            entry,
            severity: 'error',
            fields: [fieldName],
            message: `Metadata field ${fieldName}:'${value}' is in the future.`,
        });
    }
}

function isCalendarDay(year: number, month: number, day: number) {
    const date = new Date(Date.UTC(year, month - 1, day));
    return date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day;
}

/** Suggests an ISO date only where the reading is unambiguous: YYYY/MM/DD, or DD/MM/YYYY with a day above 12. */
function isoSuggestion(value: string): string | undefined {
    const pad = (n: string) => n.padStart(2, '0');
    const ymd = /^(\d{4})[./](\d{1,2})[./](\d{1,2})$/.exec(value);
    if (ymd) return `${ymd[1]}-${pad(ymd[2])}-${pad(ymd[3])}`;
    const dmy = /^(\d{1,2})[./-](\d{1,2})[./-](\d{4})$/.exec(value);
    if (dmy === null) return undefined;
    const [first, second] = [Number(dmy[1]), Number(dmy[2])];
    if (first > 12 && second <= 12) return `${dmy[3]}-${pad(dmy[2])}-${pad(dmy[1])}`;
    if (second > 12 && first <= 12) return `${dmy[3]}-${pad(dmy[1])}-${pad(dmy[2])}`;
    return undefined;
}

const GZIP_MAGIC = [0x1f, 0x8b];
const ZIP_MAGIC = [0x50, 0x4b, 0x03, 0x04];
const ZSTD_MAGIC = [0x28, 0xb5, 0x2f, 0xfd];
const OLE_MAGIC = [0xd0, 0xcf, 0x11, 0xe0];
const PDF_MAGIC = [0x25, 0x50, 0x44, 0x46];

function startsWith(bytes: Uint8Array, magic: number[]) {
    return magic.every((byte, i) => bytes[i] === byte);
}

/** Matches characters that cannot appear in a plain-text FASTA file. Same rule as the backend's FastaReader. */
const INVALID_CHARACTER = /[^\t\n\r\x20-\x7E]/;

function checkSequences(
    file: { name: string; bytes: Uint8Array },
    metadata: ParsedMetadata,
    maxSequencesPerEntry: number,
    issues: PreflightIssue[],
): number | undefined {
    const fileIssue = (message: string, hint?: string) =>
        issues.push({ entry: FILE, severity: 'error', fields: ['sequence file'], message, values: [], hint });

    let bytes = file.bytes;
    const name = file.name.toLowerCase();
    if (startsWith(bytes, ZIP_MAGIC)) {
        if (name.endsWith('.zip')) return undefined;
        fileIssue(
            `The sequence file '${file.name}' is a ZIP archive or an Office document (e.g. Word or Excel), not a FASTA file.`,
            'Export the sequences as plain-text FASTA.',
        );
        return undefined;
    }
    if (startsWith(bytes, OLE_MAGIC) || startsWith(bytes, PDF_MAGIC)) {
        fileIssue(
            `The sequence file '${file.name}' is a binary document (e.g. an old Word file or a PDF), not a FASTA file.`,
            'Export the sequences as plain-text FASTA.',
        );
        return undefined;
    }
    try {
        if (startsWith(bytes, GZIP_MAGIC)) {
            bytes = fflate.gunzipSync(bytes);
            if (startsWith(bytes, GZIP_MAGIC)) {
                fileIssue(
                    `The sequence file '${file.name}' is compressed twice (gzip inside gzip).`,
                    'Decompress it once more, or upload the uncompressed file.',
                );
                return undefined;
            }
        } else if (startsWith(bytes, ZSTD_MAGIC)) {
            bytes = fzstd.decompress(bytes);
        } else if (name.endsWith('.xz')) {
            return undefined;
        }
    } catch {
        fileIssue(`The sequence file '${file.name}' could not be decompressed.`);
        return undefined;
    }
    if (name.endsWith('.gz') && bytes === file.bytes) {
        fileIssue(
            `The sequence file '${file.name}' ends in .gz but is not gzip-compressed.`,
            'Rename it without .gz, or compress it.',
        );
        return undefined;
    }

    const text = new TextDecoder('utf-8').decode(bytes);
    const firstContent = text.split(/\r?\n/).find((line) => line.trim() !== '');
    if (firstContent === undefined) {
        fileIssue('The sequence file is empty.');
        return undefined;
    }
    if (!firstContent.startsWith('>')) {
        fileIssue(`The sequence file '${file.name}' does not start with a FASTA header line ('>' followed by the ID).`);
        return undefined;
    }
    const invalid = INVALID_CHARACTER.exec(text);
    if (invalid !== null) {
        fileIssue(
            `The sequence file contains an invalid character at position ${invalid.index + 1}; it does not look like plain text.`,
            'Export the sequences as plain-text FASTA, not e.g. a Word document.',
        );
        return undefined;
    }

    const fastaIds: string[] = [];
    for (const line of text.split(/\r?\n/)) {
        if (line.startsWith('>')) fastaIds.push(line.substring(1).trim().split(/\s+/)[0] ?? '');
    }
    const fastaIdCounts = new Map<string, number>();
    for (const id of fastaIds) fastaIdCounts.set(id, (fastaIdCounts.get(id) ?? 0) + 1);
    for (const [id, count] of fastaIdCounts) {
        if (count > 1) {
            issues.push({
                entry: { kind: 'fastaId', row: 0, id },
                severity: 'error',
                fields: ['sequence file'],
                message: `Sequence file contains at least one duplicate FASTA ID: '${id}'.`,
            });
        }
    }

    const expected = new Map<string, PreflightEntry>();
    for (const { entry, fastaIds: ids } of metadata.rows) {
        if (ids.length > maxSequencesPerEntry) {
            issues.push({
                entry,
                severity: 'error',
                fields: [FASTA_IDS_FIELD],
                message: `Entry has ${ids.length} sequences, more than the ${maxSequencesPerEntry} allowed for this organism.`,
                values: [],
            });
        }
        for (const id of ids) expected.set(id, entry);
    }

    const missingFromFasta = [...expected.entries()].filter(([id]) => !fastaIdCounts.has(id));
    const fastaOnly = [...fastaIdCounts.keys()].filter((id) => !expected.has(id));

    const fastaIdHint = metadata.hasFastaIdsColumn
        ? `Each FASTA ID listed in the '${FASTA_IDS_FIELD}' column must be the ID in a FASTA header (the text after '>' up to the first space).`
        : `Without a '${FASTA_IDS_FIELD}' column, the FASTA ID (the text after '>' up to the first space) must equal the ID in the metadata.`;
    const segmentedHint = segmentedFastaHint(fastaOnly, metadata, maxSequencesPerEntry);
    const matchHint =
        segmentedHint ??
        affixHint(
            fastaOnly,
            missingFromFasta.map(([id]) => id),
        ) ??
        fastaIdHint;

    for (const [id, entry] of missingFromFasta) {
        issues.push({
            entry,
            severity: 'error',
            fields: [metadata.hasFastaIdsColumn ? FASTA_IDS_FIELD : SUBMISSION_ID_INPUT_FIELD],
            message: `Metadata file contains FASTA ID '${id}' that is not present in the sequence file.`,
            hint: matchHint,
        });
    }
    for (const id of fastaOnly) {
        issues.push({
            entry: { kind: 'fastaId', row: 0, id },
            severity: 'error',
            fields: ['sequence file'],
            message: `Sequence file contains FASTA ID '${id}' that is not present in the metadata file.`,
            hint: matchHint,
        });
    }
    return fastaIds.length;
}

/** For multi-segment organisms: FASTA IDs like `sample1_L` without a fastaIds column are the most common mismatch. */
function segmentedFastaHint(fastaOnly: string[], metadata: ParsedMetadata, maxSequencesPerEntry: number) {
    if (maxSequencesPerEntry <= 1 || metadata.hasFastaIdsColumn || fastaOnly.length === 0) return undefined;
    const ids = metadata.rows.map((r) => r.entry.id);
    const example = ids
        .map((id) => fastaOnly.filter((fastaId) => fastaId.startsWith(id) && fastaId !== id))
        .find((segments) => segments.length > 0);
    if (example === undefined) return undefined;
    return (
        `This organism has several segments per entry. Add a '${FASTA_IDS_FIELD}' column that lists, separated by spaces, ` +
        `the FASTA IDs of each entry's segments, e.g. '${example.join(' ')}'.`
    );
}

/** FASTA IDs that are the metadata IDs with the same text before or after them, e.g. `WNV/sample_01` for `sample_01`. */
function affixHint(fastaOnly: string[], missingIds: string[]) {
    if (fastaOnly.length === 0 || missingIds.length === 0) return undefined;
    const missing = new Set(missingIds);
    const affixes = new Map<string, number>();
    for (const fastaId of fastaOnly) {
        for (let start = 0; start <= fastaId.length; start++) {
            for (let end = fastaId.length; end > start; end--) {
                if (missing.has(fastaId.slice(start, end)) && (start > 0 || end < fastaId.length)) {
                    const key = `${fastaId.slice(0, start)}\u0000${fastaId.slice(end)}`;
                    affixes.set(key, (affixes.get(key) ?? 0) + 1);
                    start = fastaId.length;
                    break;
                }
            }
        }
    }
    const best = [...affixes.entries()].sort((a, b) => b[1] - a[1]).at(0);
    if (best === undefined || best[1] < Math.ceil(fastaOnly.length / 2)) return undefined;
    const [prefix, suffix] = best[0].split('\u0000');
    const parts = [prefix !== '' ? `start with '${prefix}'` : '', suffix !== '' ? `end with '${suffix}'` : '']
        .filter(Boolean)
        .join(' and ');
    return `${best[1]} FASTA IDs are metadata IDs that ${parts}. Remove that from the FASTA headers, or use the full FASTA IDs as IDs in the metadata.`;
}

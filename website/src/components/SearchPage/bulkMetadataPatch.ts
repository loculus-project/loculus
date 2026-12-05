import Papa from 'papaparse';

/** Patch cell value that sets a field to empty; an empty cell leaves it unchanged. Mirrors the backend. */
export const PATCH_CLEAR_VALUE = '<clear>';

const ACCESSION_COLUMN = 'accession';
const VERSION_COLUMN = 'version';
const VERSION_COMMENT_COLUMN = 'versionComment';

/** The submitted values of one selected accession version. */
export type CurrentEntry = {
    accession: string;
    version: number;
    values: Record<string, string | null>;
};

export type FieldChange = {
    field: string;
    current: string;
    next: string;
};

/** What one entry's revision changes; `changes` is empty if the entry stays as it is. */
export type EntryPatch = {
    accession: string;
    version: number;
    changes: FieldChange[];
    versionComment?: string;
};

/** Set `field` to `value` on every selected entry; an empty `value` clears the field. */
export type FieldEdit = {
    field: string;
    value: string;
};

const diff = (entry: CurrentEntry, field: string, next: string): FieldChange[] => {
    const current = entry.values[field] ?? '';
    return current === next ? [] : [{ field, current, next }];
};

export const previewFieldEdits = (current: CurrentEntry[], edits: FieldEdit[]): EntryPatch[] =>
    current.map((entry) => ({
        accession: entry.accession,
        version: entry.version,
        changes: edits.flatMap((edit) => diff(entry, edit.field, edit.value)),
    }));

const quoteTsvCell = (value: string) => (/["\t\n\r]/.test(value) ? `"${value.replaceAll('"', '""')}"` : value);

const toTsv = (rows: string[][]) => rows.map((row) => row.map(quoteTsvCell).join('\t')).join('\n') + '\n';

/**
 * A /revise-metadata file for every entry that changes something.
 * Each row names the version the preview was computed from, so the revision starts from exactly that data.
 * Fields an entry does not change are left empty, which the backend reads as "unchanged".
 */
export const buildPatchTsv = (entries: EntryPatch[], defaultVersionComment: string): string => {
    const changed = entries.filter((entry) => entry.changes.length > 0);
    const fields = [...new Set(changed.flatMap((entry) => entry.changes.map((change) => change.field)))];
    const comment = (entry: EntryPatch) => entry.versionComment ?? defaultVersionComment;
    const withComment = changed.some((entry) => comment(entry) !== '');

    const header = [ACCESSION_COLUMN, VERSION_COLUMN, ...fields, ...(withComment ? [VERSION_COMMENT_COLUMN] : [])];
    const rows = changed.map((entry) => {
        const next = new Map(entry.changes.map((change) => [change.field, change.next]));
        return [
            entry.accession,
            entry.version.toString(),
            ...fields.map((field) => {
                const value = next.get(field);
                if (value === undefined) {
                    return '';
                }
                return value === '' ? PATCH_CLEAR_VALUE : value;
            }),
            ...(withComment ? [comment(entry)] : []),
        ];
    });
    return toTsv([header, ...rows]);
};

/** A patch file prefilled with the current values of the selected entries, to be edited and uploaded again. */
export const buildPatchTemplateTsv = (current: CurrentEntry[], fields: string[]): string =>
    toTsv([
        [ACCESSION_COLUMN, VERSION_COLUMN, ...fields],
        ...current.map((entry) => [
            entry.accession,
            entry.version.toString(),
            ...fields.map((field) => entry.values[field] ?? ''),
        ]),
    ]);

export type UploadedPatchPreview = {
    entries: EntryPatch[];
    /** Cells left empty where the entry has a value: they leave it unchanged, which may surprise. */
    emptiedCells: number;
};

export type UploadedPatchResult = { ok: true; value: UploadedPatchPreview } | { ok: false; errors: string[] };

/**
 * Compares an uploaded patch file with the current values of the selected entries.
 * Cells equal to the current value change nothing, so an edited template yields only the edits.
 */
export const previewUploadedPatch = (
    tsv: string,
    current: CurrentEntry[],
    patchableFields: string[],
): UploadedPatchResult => {
    const parsed = Papa.parse<string[]>(tsv.replace(/^\uFEFF/, ''), { delimiter: '\t', skipEmptyLines: 'greedy' });
    if (parsed.data.length === 0) {
        return { ok: false, errors: ['The file is empty.'] };
    }
    const [header, ...rows] = parsed.data;
    const columns = header.map((column) => column.trim());
    const errors: string[] = [];

    const accessionIndex = columns.indexOf(ACCESSION_COLUMN);
    if (accessionIndex === -1) {
        errors.push(`The file needs an '${ACCESSION_COLUMN}' column.`);
    }
    const versionIndex = columns.indexOf(VERSION_COLUMN);
    const commentIndex = columns.indexOf(VERSION_COMMENT_COLUMN);
    const patchable = new Set(patchableFields);
    const fieldColumns = columns
        .map((name, index) => ({ name, index }))
        .filter(({ index }) => index !== accessionIndex && index !== versionIndex && index !== commentIndex);
    const unknown = fieldColumns.filter(({ name }) => !patchable.has(name)).map(({ name }) => name);
    if (unknown.length > 0) {
        errors.push(`These columns are not editable metadata fields: ${unknown.join(', ')}.`);
    }
    const duplicateColumns = columns.filter((name, index) => columns.indexOf(name) !== index);
    if (duplicateColumns.length > 0) {
        errors.push(`These columns appear more than once: ${[...new Set(duplicateColumns)].join(', ')}.`);
    }
    if (errors.length > 0) {
        return { ok: false, errors };
    }

    const byAccession = new Map(current.map((entry) => [entry.accession, entry]));
    const seen = new Set<string>();
    const patches = new Map<string, EntryPatch>();
    let emptiedCells = 0;
    rows.forEach((row, rowIndex) => {
        const line = rowIndex + 2;
        const accession = (row[accessionIndex] ?? '').trim();
        const entry = byAccession.get(accession);
        if (entry === undefined) {
            errors.push(
                accession === ''
                    ? `Line ${line} has no accession.`
                    : `Line ${line}: ${accession} is not among the selected sequences.`,
            );
            return;
        }
        if (seen.has(accession)) {
            errors.push(`Line ${line}: ${accession} appears more than once.`);
            return;
        }
        seen.add(accession);
        const version = versionIndex === -1 ? '' : (row[versionIndex] ?? '').trim();
        if (version !== '' && version !== entry.version.toString()) {
            errors.push(`Line ${line}: ${accession} has version ${version}, but version ${entry.version} is selected.`);
            return;
        }
        const changes = fieldColumns.flatMap(({ name, index }) => {
            const cell = row[index] ?? '';
            if (cell === '') {
                if ((entry.values[name] ?? '') !== '') {
                    emptiedCells++;
                }
                return [];
            }
            return diff(entry, name, cell === PATCH_CLEAR_VALUE ? '' : cell);
        });
        const versionComment = commentIndex === -1 ? '' : (row[commentIndex] ?? '').trim();
        patches.set(accession, {
            accession,
            version: entry.version,
            changes,
            ...(versionComment === '' ? {} : { versionComment }),
        });
    });
    if (errors.length > 0) {
        return { ok: false, errors };
    }

    const entries = current.map(
        (entry) => patches.get(entry.accession) ?? { accession: entry.accession, version: entry.version, changes: [] },
    );
    return { ok: true, value: { entries, emptiedCells } };
};

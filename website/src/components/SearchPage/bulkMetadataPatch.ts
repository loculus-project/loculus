/** Patch cell value that sets a field to empty; an empty cell leaves it unchanged. Mirrors the backend. */
export const PATCH_CLEAR_VALUE = '<clear>';

export type CurrentFieldValue = {
    accession: string;
    version: number;
    value: string | null;
};

export type PatchPreviewRow = CurrentFieldValue & {
    newValue: string;
    changes: boolean;
};

export const previewPatch = (current: CurrentFieldValue[], newValue: string): PatchPreviewRow[] =>
    current.map((row) => ({
        ...row,
        newValue,
        changes: (row.value ?? '') !== newValue,
    }));

const quoteTsvCell = (value: string) => (/["\t\n\r]/.test(value) ? `"${value.replaceAll('"', '""')}"` : value);

/**
 * A /revise-metadata file that changes `field` on every row that changes something.
 * Each row names the version the preview was computed from, so the revision starts from exactly that data.
 */
export const buildPatchTsv = (field: string, rows: PatchPreviewRow[], versionComment: string): string => {
    const header = ['accession', 'version', field, ...(versionComment === '' ? [] : ['versionComment'])];
    const lines = rows
        .filter((row) => row.changes)
        .map((row) =>
            [
                row.accession,
                row.version.toString(),
                row.newValue === '' ? PATCH_CLEAR_VALUE : row.newValue,
                ...(versionComment === '' ? [] : [versionComment]),
            ]
                .map(quoteTsvCell)
                .join('\t'),
        );
    return [header.join('\t'), ...lines].join('\n') + '\n';
};

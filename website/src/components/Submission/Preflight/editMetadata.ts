import Papa from 'papaparse';

import { applyBulkEdit, type BulkEditOperation, planBulkEdit } from '../../BulkEdit/bulkEditOperation.ts';

/** A metadata TSV held in memory, so that bulk edits from the preflight can change it before upload. */
export type MetadataTable = { header: string[]; rows: string[][] };

/** Parses like the preflight does, so that row numbers match its issues (the header is row 1). */
export function parseMetadataTable(text: string): MetadataTable {
    const parsed = Papa.parse<string[]>(text, { delimiter: '\t', skipEmptyLines: 'greedy' });
    const [header = [], ...rows] = parsed.data;
    return { header: header.map((name) => name.trim()), rows };
}

export function serializeMetadataTable(table: MetadataTable): string {
    return Papa.unparse([table.header, ...table.rows], { delimiter: '\t', newline: '\n' }) + '\n';
}

/** Row numbers as the preflight counts them: the first data row is row 2. */
const rowNumber = (index: number) => index + 2;

/** The rows an operation would change, with their row numbers and before -> after values. */
export function planMetadataEdit(table: MetadataTable, operation: BulkEditOperation, onlyRows?: Set<number>) {
    const column = table.header.indexOf(operation.field);
    const items = table.rows.flatMap((cells, index) =>
        onlyRows === undefined || onlyRows.has(rowNumber(index))
            ? [{ row: rowNumber(index), value: column < 0 ? '' : (cells[column] ?? '') }]
            : [],
    );
    return planBulkEdit(items, operation);
}

/**
 * Applies the operation to the rows (all, or the given row numbers). A field that is not a column yet,
 * e.g. a missing required one, is added as the last column.
 */
export function applyMetadataEdit(
    table: MetadataTable,
    operation: BulkEditOperation,
    onlyRows?: Set<number>,
): MetadataTable {
    const column = table.header.indexOf(operation.field);
    const isNewColumn = column < 0;
    const rows = table.rows.map((cells, index) => {
        const selected = onlyRows === undefined || onlyRows.has(rowNumber(index));
        if (isNewColumn) {
            // Appended to each row, so a row with too few or too many fields keeps its offset to the header
            return [...cells, selected ? applyBulkEdit('', operation) : ''];
        }
        if (!selected) return cells;
        const updated = [...cells];
        while (updated.length <= column) updated.push('');
        updated[column] = applyBulkEdit(updated[column], operation);
        return updated;
    });
    return { header: isNewColumn ? [...table.header, operation.field] : table.header, rows };
}

/** `metadata.xlsx` -> `metadata.corrected.tsv`; the edited file is always TSV. */
export function correctedFileName(originalName: string) {
    const base = originalName.replace(/\.(gz|zst|zip|xz)$/i, '').replace(/\.(tsv|xlsx|xls|txt)$/i, '');
    return `${base.replace(/\.corrected$/, '')}.corrected.tsv`;
}

import { describe, expect, test } from 'vitest';

import {
    applyMetadataEdit,
    correctedFileName,
    parseMetadataTable,
    planMetadataEdit,
    serializeMetadataTable,
} from './editMetadata.ts';
import type { BulkEditOperation } from '../../BulkEdit/bulkEditOperation.ts';

const tsv = ['id\tsequencingInstrument\tdate', 'a\tMiSeq\t13/02/2024', 'b\tMiSeq\t2024-02-02', 'c\tNextSeq\t'].join(
    '\n',
);

const miseq: BulkEditOperation = {
    kind: 'replace',
    field: 'sequencingInstrument',
    find: 'miseq',
    replaceWith: 'Illumina MiSeq',
    wholeValue: true,
    caseSensitive: false,
};

describe('editMetadata', () => {
    test('plans and applies an edit with the row numbers of the preflight', () => {
        const table = parseMetadataTable(tsv);
        expect(planMetadataEdit(table, miseq)).toEqual([
            { row: 2, before: 'MiSeq', after: 'Illumina MiSeq' },
            { row: 3, before: 'MiSeq', after: 'Illumina MiSeq' },
        ]);
        expect(planMetadataEdit(table, miseq, new Set([3]))).toHaveLength(1);

        const edited = applyMetadataEdit(table, miseq, new Set([3]));
        expect(edited.rows.map((row) => row[1])).toEqual(['MiSeq', 'Illumina MiSeq', 'NextSeq']);
        expect(table.rows[1][1]).toBe('MiSeq');
    });

    test('applies suggestions and round-trips through TSV', () => {
        const table = parseMetadataTable(tsv);
        const edited = applyMetadataEdit(table, {
            kind: 'suggestions',
            field: 'date',
            replacements: Object.fromEntries([['13/02/2024', '2024-02-13']]),
        });
        expect(serializeMetadataTable(edited)).toBe(
            ['id\tsequencingInstrument\tdate', 'a\tMiSeq\t2024-02-13', 'b\tMiSeq\t2024-02-02', 'c\tNextSeq\t', ''].join(
                '\n',
            ),
        );
    });

    test('adds a missing column, filled only in the chosen rows', () => {
        const table = parseMetadataTable(tsv);
        const edited = applyMetadataEdit(table, { kind: 'set', field: 'host', value: 'Homo sapiens' }, new Set([2, 4]));
        expect(edited.header).toEqual(['id', 'sequencingInstrument', 'date', 'host']);
        expect(edited.rows.map((row) => row[3])).toEqual(['Homo sapiens', '', 'Homo sapiens']);
    });

    test('names the corrected copy after the original', () => {
        expect(correctedFileName('metadata.tsv')).toBe('metadata.corrected.tsv');
        expect(correctedFileName('Batch 1.xlsx.gz')).toBe('Batch 1.corrected.tsv');
        expect(correctedFileName('metadata.corrected.tsv')).toBe('metadata.corrected.tsv');
    });
});

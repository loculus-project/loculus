import { describe, expect, it } from 'vitest';

import { buildPatchTsv, previewPatch } from './bulkMetadataPatch';

describe('previewPatch', () => {
    it('marks rows that already have the new value as unchanged', () => {
        const preview = previewPatch(
            [
                { accession: 'A', version: 1, value: 'Homo sapiens' },
                { accession: 'B', version: 2, value: 'Gallus gallus' },
                { accession: 'C', version: 1, value: null },
            ],
            'Gallus gallus',
        );

        expect(preview.map((row) => row.changes)).toEqual([true, false, true]);
    });

    it('treats a missing value as empty when clearing', () => {
        const preview = previewPatch(
            [
                { accession: 'A', version: 1, value: null },
                { accession: 'B', version: 1, value: 'x' },
            ],
            '',
        );

        expect(preview.map((row) => row.changes)).toEqual([false, true]);
    });
});

describe('buildPatchTsv', () => {
    it('writes one row per changed entry with its base version', () => {
        const preview = previewPatch(
            [
                { accession: 'A', version: 1, value: 'Homo sapiens' },
                { accession: 'B', version: 3, value: 'Gallus gallus' },
            ],
            'Gallus gallus',
        );

        expect(buildPatchTsv('host', preview, 'fix host')).toBe(
            'accession\tversion\thost\tversionComment\nA\t1\tGallus gallus\tfix host\n',
        );
    });

    it('writes the clear marker for an empty new value and omits an empty comment', () => {
        const preview = previewPatch([{ accession: 'A', version: 1, value: 'x' }], '');

        expect(buildPatchTsv('host', preview, '')).toBe('accession\tversion\thost\nA\t1\t<clear>\n');
    });

    it('quotes values with quotes or tabs', () => {
        const preview = previewPatch([{ accession: 'A', version: 1, value: null }], 'say "hi"');

        expect(buildPatchTsv('note', preview, '')).toBe('accession\tversion\tnote\nA\t1\t"say ""hi"""\n');
    });
});

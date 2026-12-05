import { describe, expect, it } from 'vitest';

import {
    buildPatchTemplateTsv,
    buildPatchTsv,
    type CurrentEntry,
    previewFieldEdits,
    previewUploadedPatch,
} from './bulkMetadataPatch';

const current: CurrentEntry[] = [
    { accession: 'A', version: 1, values: { host: 'Homo sapiens', country: 'Kenya', note: null } },
    { accession: 'B', version: 3, values: { host: 'Gallus gallus', country: 'Kenya', note: 'x' } },
];

const patchable = ['host', 'country', 'note'];

describe('previewFieldEdits', () => {
    it('lists every changed field per entry and skips fields that already have the value', () => {
        const preview = previewFieldEdits(current, [
            { field: 'host', value: 'Gallus gallus' },
            { field: 'country', value: 'Uganda' },
        ]);

        expect(preview).toEqual([
            {
                accession: 'A',
                version: 1,
                changes: [
                    { field: 'host', current: 'Homo sapiens', next: 'Gallus gallus' },
                    { field: 'country', current: 'Kenya', next: 'Uganda' },
                ],
            },
            { accession: 'B', version: 3, changes: [{ field: 'country', current: 'Kenya', next: 'Uganda' }] },
        ]);
    });

    it('treats a missing value as empty when clearing', () => {
        const preview = previewFieldEdits(current, [{ field: 'note', value: '' }]);

        expect(preview.map((entry) => entry.changes.length)).toEqual([0, 1]);
    });
});

describe('buildPatchTsv', () => {
    it('writes one row per changed entry, with empty cells for the fields it leaves alone', () => {
        const preview = previewFieldEdits(current, [
            { field: 'host', value: 'Gallus gallus' },
            { field: 'country', value: 'Uganda' },
        ]);

        expect(buildPatchTsv(preview, 'fix host')).toBe(
            'accession\tversion\thost\tcountry\tversionComment\n' +
                'A\t1\tGallus gallus\tUganda\tfix host\n' +
                'B\t3\t\tUganda\tfix host\n',
        );
    });

    it('writes the clear marker, skips unchanged entries and omits an empty comment', () => {
        const preview = previewFieldEdits(current, [{ field: 'note', value: '' }]);

        expect(buildPatchTsv(preview, '')).toBe('accession\tversion\tnote\nB\t3\t<clear>\n');
    });

    it('prefers a per-entry comment over the default', () => {
        const preview = previewFieldEdits(current, [{ field: 'country', value: 'Uganda' }]);
        preview[0].versionComment = 'own';

        expect(buildPatchTsv(preview, 'default')).toBe(
            'accession\tversion\tcountry\tversionComment\nA\t1\tUganda\town\nB\t3\tUganda\tdefault\n',
        );
    });

    it('quotes values with quotes or tabs', () => {
        const preview = previewFieldEdits([current[0]], [{ field: 'note', value: 'say "hi"' }]);

        expect(buildPatchTsv(preview, '')).toBe('accession\tversion\tnote\nA\t1\t"say ""hi"""\n');
    });
});

describe('buildPatchTemplateTsv', () => {
    it('prefills the selected accessions, versions and current values', () => {
        expect(buildPatchTemplateTsv(current, ['host', 'note'])).toBe(
            'accession\tversion\thost\tnote\nA\t1\tHomo sapiens\t\nB\t3\tGallus gallus\tx\n',
        );
    });
});

describe('previewUploadedPatch', () => {
    it('turns an edited template into only the edits', () => {
        const template = buildPatchTemplateTsv(current, patchable);
        const edited = template.replace('A\t1\tHomo sapiens', 'A\t1\tGallus gallus').replace('\tx\n', '\ty\n');

        const result = previewUploadedPatch(edited, current, patchable);

        expect(result).toEqual({
            ok: true,
            value: {
                emptiedCells: 0,
                entries: [
                    {
                        accession: 'A',
                        version: 1,
                        changes: [{ field: 'host', current: 'Homo sapiens', next: 'Gallus gallus' }],
                    },
                    { accession: 'B', version: 3, changes: [{ field: 'note', current: 'x', next: 'y' }] },
                ],
            },
        });
    });

    it('round-trips through buildPatchTsv with different values per entry', () => {
        const file = 'accession\tcountry\nA\tUganda\nB\tTanzania\n';

        const result = previewUploadedPatch(file, current, patchable);
        if (!result.ok) throw new Error(result.errors.join());

        expect(buildPatchTsv(result.value.entries, '')).toBe(
            'accession\tversion\tcountry\nA\t1\tUganda\nB\t3\tTanzania\n',
        );
    });

    it('reads <clear> as empty, leaves empty cells unchanged and counts the ones that hide a value', () => {
        const file = 'accession\tnote\thost\nB\t<clear>\t\nA\t\t\n';

        const result = previewUploadedPatch(file, current, patchable);

        expect(result).toEqual({
            ok: true,
            value: {
                emptiedCells: 2,
                entries: [
                    { accession: 'A', version: 1, changes: [] },
                    { accession: 'B', version: 3, changes: [{ field: 'note', current: 'x', next: '' }] },
                ],
            },
        });
    });

    it('takes a per-row versionComment and handles a BOM and quoted cells', () => {
        const file = '\uFEFFaccession\tnote\tversionComment\nA\t"a\tb"\tper row\n';

        const result = previewUploadedPatch(file, current, patchable);

        expect(result.ok && result.value.entries[0]).toEqual({
            accession: 'A',
            version: 1,
            changes: [{ field: 'note', current: '', next: 'a\tb' }],
            versionComment: 'per row',
        });
    });

    it('rejects a file without an accession column, with unknown or duplicate columns', () => {
        expect(previewUploadedPatch('host\nx\n', current, patchable)).toEqual({
            ok: false,
            errors: ["The file needs an 'accession' column."],
        });
        expect(previewUploadedPatch('accession\tfoo\thost\thost\nA\t1\tx\ty\n', current, patchable)).toEqual({
            ok: false,
            errors: [
                'These columns are not editable metadata fields: foo.',
                'These columns appear more than once: host.',
            ],
        });
    });

    it('rejects rows for unselected accessions, duplicates, other versions and missing accessions', () => {
        const file = 'accession\tversion\thost\nZ\t1\tx\nA\t1\tx\nA\t1\ty\nB\t2\tx\n\t\tx\n';

        expect(previewUploadedPatch(file, current, patchable)).toEqual({
            ok: false,
            errors: [
                'Line 2: Z is not among the selected sequences.',
                'Line 4: A appears more than once.',
                'Line 5: B has version 2, but version 3 is selected.',
                'Line 6 has no accession.',
            ],
        });
    });

    it('rejects an empty file', () => {
        expect(previewUploadedPatch('', current, patchable)).toEqual({ ok: false, errors: ['The file is empty.'] });
    });
});

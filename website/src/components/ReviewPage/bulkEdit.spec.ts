import { describe, expect, test, vi } from 'vitest';

import {
    applyBulkEdit,
    type BulkEditOperation,
    parseSubmittedMetadataNdjson,
    planBulkEdit,
    runBulkEdit,
    summarizeChanges,
} from './bulkEdit.ts';
import { processedStatus, receivedStatus, type SequenceEntryToEdit } from '../../types/backend.ts';

const replaceHuman: BulkEditOperation = {
    kind: 'replace',
    field: 'host',
    find: 'human',
    replaceWith: 'Homo sapiens',
    wholeValue: true,
    caseSensitive: false,
};

describe('applyBulkEdit', () => {
    test('whole-value replace ignores case and surrounding whitespace', () => {
        expect(applyBulkEdit('Human ', replaceHuman)).toBe('Homo sapiens');
        expect(applyBulkEdit('human-like', replaceHuman)).toBe('human-like');
        expect(applyBulkEdit(undefined, replaceHuman)).toBe('');
    });

    test('substring replace replaces every occurrence, literally', () => {
        const operation: BulkEditOperation = { ...replaceHuman, find: '.', replaceWith: '-', wholeValue: false };
        expect(applyBulkEdit('2024.01.02', operation)).toBe('2024-01-02');
    });

    test('replacement text is not interpreted as a pattern', () => {
        const operation: BulkEditOperation = { ...replaceHuman, replaceWith: '$&$&' };
        expect(applyBulkEdit('human', operation)).toBe('$&$&');
    });

    test('set replaces any value, including empty ones', () => {
        expect(applyBulkEdit(null, { kind: 'set', field: 'host', value: 'Homo sapiens' })).toBe('Homo sapiens');
    });
});

describe('planBulkEdit and summarizeChanges', () => {
    test('only lists entries that change', () => {
        const changes = planBulkEdit(
            [
                { accession: 'a1', version: 1, value: 'human' },
                { accession: 'a2', version: 1, value: 'Human' },
                { accession: 'a3', version: 2, value: 'Homo sapiens' },
            ],
            replaceHuman,
        );
        expect(changes.map((c) => c.accession)).toEqual(['a1', 'a2']);
        expect(summarizeChanges(changes)).toEqual([
            { before: 'human', after: 'Homo sapiens', count: 1 },
            { before: 'Human', after: 'Homo sapiens', count: 1 },
        ]);
    });
});

function dataToEdit(accession: string, host: string, status: SequenceEntryToEdit['status'] = processedStatus) {
    return {
        accession,
        version: 1,
        status,
        groupId: 1,
        submissionId: `sub-${accession}`,
        errors: null,
        warnings: null,
        submittedData: {
            metadata: { submissionId: `sub-${accession}`, host },
            unalignedNucleotideSequences: { main: 'ACGT' },
            files: null,
        },
        processedData: {
            metadata: {},
            unalignedNucleotideSequences: {},
            alignedNucleotideSequences: {},
            nucleotideInsertions: {},
            alignedAminoAcidSequences: {},
            aminoAcidInsertions: {},
            sequenceNameToFastaId: {},
            files: null,
        },
    } satisfies SequenceEntryToEdit;
}

describe('runBulkEdit', () => {
    test('submits edited metadata with unchanged sequences, skips and reports per entry', async () => {
        const store: Record<string, SequenceEntryToEdit> = {
            a1: dataToEdit('a1', 'human'),
            a2: dataToEdit('a2', 'Homo sapiens'),
            a3: dataToEdit('a3', 'human', receivedStatus),
            a4: dataToEdit('a4', 'human'),
        };
        const submitEditedData = vi.fn((data: { accession: string }) =>
            data.accession === 'a4' ? Promise.reject(new Error('422 Unprocessable')) : Promise.resolve(),
        );
        const onProgress = vi.fn();

        const result = await runBulkEdit(
            ['a1', 'a2', 'a3', 'a4'].map((accession) => ({ accession, version: 1 })),
            replaceHuman,
            { getDataToEdit: ({ accession }) => Promise.resolve(store[accession]), submitEditedData },
            { concurrency: 2, onProgress },
        );

        expect(result.edited).toEqual([{ accession: 'a1', version: 1 }]);
        expect(result.skipped.map((e) => e.accession).sort()).toEqual(['a2', 'a3']);
        expect(result.failed).toEqual([{ accession: 'a4', version: 1, message: '422 Unprocessable' }]);
        expect(submitEditedData).toHaveBeenCalledWith({
            accession: 'a1',
            version: 1,
            data: {
                metadata: { submissionId: 'sub-a1', host: 'Homo sapiens' },
                unalignedNucleotideSequences: { main: 'ACGT' },
                files: null,
            },
        });
        expect(onProgress).toHaveBeenLastCalledWith(4, 4);
    });
});

describe('parseSubmittedMetadataNdjson', () => {
    test('reads one value per accession version and drops revocations', () => {
        const ndjson = [
            '{"accession":"a1","version":1,"submitter":"x","isRevocation":false,"submittedMetadata":{"host":"human"}}',
            '{"accession":"a2","version":2,"submitter":"x","isRevocation":true,"submittedMetadata":null}',
            '',
        ].join('\n');
        expect(parseSubmittedMetadataNdjson(ndjson, 'host')).toEqual([{ accession: 'a1', version: 1, value: 'human' }]);
    });
});

import { describe, expect, test } from 'vitest';

import {
    applyBulkEdit,
    type BulkEditOperation,
    planBulkEdit,
    prefillFromIssueGroup,
    summarizeChanges,
} from './bulkEditOperation.ts';
import type { IssueGroup } from '../ReviewPage/groupProcessingIssues.ts';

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

describe('suggestions', () => {
    test('replace whole values by their suggestion and leave other values alone', () => {
        const operation: BulkEditOperation = {
            kind: 'suggestions',
            field: 'date',
            replacements: Object.fromEntries([['13/02/2024', '2024-02-13']]),
        };
        expect(applyBulkEdit(' 13/02/2024', operation)).toBe('2024-02-13');
        expect(applyBulkEdit('02/02/2024', operation)).toBe('02/02/2024');
        expect(applyBulkEdit('constructor', operation)).toBe('constructor');
    });
});

function group(overrides: Partial<IssueGroup<number>>): IssueGroup<number> {
    return {
        key: 'k',
        severity: 'error',
        fields: ['sequencingInstrument'],
        template: 't',
        exampleMessage: "Metadata field sequencingInstrument:'MiSeq' - not in list of accepted options.",
        entries: [1, 2],
        valueCounts: [{ value: 'MiSeq', count: 2 }],
        ...overrides,
    };
}

describe('prefillFromIssueGroup', () => {
    test('finds the most common value of the field the issue names', () => {
        expect(prefillFromIssueGroup(group({}), ['host', 'sequencingInstrument'])).toEqual({
            field: 'sequencingInstrument',
            kind: 'replace',
            find: 'MiSeq',
            replaceWith: '',
            suggestions: {},
        });
    });

    test('offers the suggestions when the issue has some', () => {
        const prefill = prefillFromIssueGroup(
            group({ valueCounts: [{ value: 'MiSeq', count: 2, suggestion: 'Illumina MiSeq' }] }),
            ['sequencingInstrument'],
        );
        expect(prefill.kind).toBe('suggestions');
        expect(prefill.suggestions).toEqual(Object.fromEntries([['MiSeq', 'Illumina MiSeq']]));
    });

    test('sets a value when the issue has none, e.g. a required value that is empty', () => {
        expect(prefillFromIssueGroup(group({ valueCounts: [] }), ['sequencingInstrument']).kind).toBe('set');
    });

    test('leaves the field open when the issue names no editable field', () => {
        expect(prefillFromIssueGroup(group({}), ['host']).field).toBeUndefined();
        expect(prefillFromIssueGroup(undefined, ['host']).kind).toBe('replace');
    });
});

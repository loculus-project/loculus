import { describe, expect, test } from 'vitest';

import { groupProcessingIssues, messageTemplate } from './groupProcessingIssues.ts';
import {
    errorsProcessingResult,
    openDataUseTermsOption,
    type ProcessingAnnotation,
    processedStatus,
    type SequenceEntryStatus,
} from '../../types/backend.ts';

function metadataAnnotation(field: string, message: string): ProcessingAnnotation {
    return {
        unprocessedFields: [{ name: field, type: 'Metadata' }],
        processedFields: [{ name: field, type: 'Metadata' }],
        message,
    };
}

function entry(
    accession: string,
    errors: ProcessingAnnotation[],
    warnings: ProcessingAnnotation[] = [],
): SequenceEntryStatus {
    return {
        accession,
        version: 1,
        submissionId: `sub-${accession}`,
        status: processedStatus,
        processingResult: errorsProcessingResult,
        isRevocation: false,
        dataUseTerms: { type: openDataUseTermsOption },
        groupId: 1,
        submitter: 'submitter',
        reviewData: { metadata: {}, errors, warnings, files: null, revision: null },
    };
}

describe('messageTemplate', () => {
    test('replaces quoted values', () => {
        expect(messageTemplate("Metadata field host:'humna' - not in list of accepted options.")).toEqual({
            template: "Metadata field host:'…' - not in list of accepted options.",
            values: ['humna'],
        });
    });

    test('replaces numbers and dates outside quotes', () => {
        expect(messageTemplate('Invalid int value: 12.5 for field coverage.')).toEqual({
            template: 'Invalid int value: … for field coverage.',
            values: ['12.5'],
        });
        expect(messageTemplate('Date is 2023-13-01 which is not in the required format YYYY-MM-DD.').template).toBe(
            'Date is … which is not in the required format YYYY-MM-DD.',
        );
    });

    test('leaves messages without values unchanged', () => {
        expect(messageTemplate('No sequence aligned.')).toEqual({ template: 'No sequence aligned.', values: [] });
    });
});

describe('groupProcessingIssues', () => {
    test('groups the same issue across entries with different values', () => {
        const groups = groupProcessingIssues([
            entry('A1', [metadataAnnotation('host', "Metadata field host:'humna' - not in list of accepted options.")]),
            entry('A2', [metadataAnnotation('host', "Metadata field host:'humna' - not in list of accepted options.")]),
            entry('A3', [
                metadataAnnotation('host', "Metadata field host:'Human ' - not in list of accepted options."),
            ]),
            entry('A4', [metadataAnnotation('date', "Metadata field date:'2030-01-01' is in the future.")]),
        ]);

        expect(groups).toHaveLength(2);
        expect(groups[0]).toMatchObject({
            severity: 'error',
            fields: ['host'],
            template: "Metadata field host:'…' - not in list of accepted options.",
            valueCounts: [
                { value: 'humna', count: 2 },
                { value: 'Human ', count: 1 },
            ],
        });
        expect(groups[0].entries.map((e) => e.accession)).toEqual(['A1', 'A2', 'A3']);
        expect(groups[1].entries.map((e) => e.accession)).toEqual(['A4']);
    });

    test('counts an entry once per group, and sorts errors before warnings', () => {
        const warning = metadataAnnotation('country', 'Country is missing.');
        const groups = groupProcessingIssues([
            entry('A1', [], [warning, warning]),
            entry('A2', [], [warning]),
            entry('A3', [metadataAnnotation('host', 'Host is missing.')]),
        ]);

        expect(groups.map((g) => [g.severity, g.entries.length])).toEqual([
            ['error', 1],
            ['warning', 2],
        ]);
    });

    test('separates the same message on different fields', () => {
        const groups = groupProcessingIssues([
            entry('A1', [metadataAnnotation('a', 'Field is required.')]),
            entry('A2', [metadataAnnotation('b', 'Field is required.')]),
        ]);
        expect(groups).toHaveLength(2);
    });

    test('ignores entries without review data', () => {
        const { reviewData: _, ...withoutReviewData } = entry('A1', []);
        expect(groupProcessingIssues([withoutReviewData])).toEqual([]);
    });
});

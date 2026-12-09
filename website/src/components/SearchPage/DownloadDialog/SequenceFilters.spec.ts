import { describe, expect, it } from 'vitest';

import type { FieldValues, Metadata, MultiFieldSearch } from '../../../types/config.ts';
import { MetadataFilterSchema, NOT_NULL_QUERY_VALUE } from '../../../utils/search.ts';
import { FieldFilterSet } from './SequenceFilters';

const makeFieldFilterSet = (
    fieldValues: FieldValues,
    metadataFields: Metadata[],
    multiFieldSearches: MultiFieldSearch[] = [],
) => {
    return new FieldFilterSet(
        new MetadataFilterSchema(metadataFields, multiFieldSearches),
        fieldValues,
        {},
        { nucleotideSegmentInfos: [], geneInfos: [] },
        {
            isMultiSegmented: false,
            segmentReferenceGenomes: {},
            segmentDisplayNames: {},
            useLapisMultiSegmentedEndpoint: false,
        },
    );
};

const identifierMfs: MultiFieldSearch = {
    name: 'identifier',
    displayName: 'Sample Identifier',
    fields: ['accessionVersion', 'submissionId'],
};

describe('FieldFilterSet.toApiParams — multi-field search advancedQuery', () => {
    it('generates advancedQuery when a multi-field search has a non-empty value', () => {
        const filter = makeFieldFilterSet({ identifier: 'test123' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe("(accessionVersion.regex='(?i)test123' or submissionId.regex='(?i)test123')");
    });

    it('does not produce advancedQuery when value is empty string', () => {
        const filter = makeFieldFilterSet({ identifier: '' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBeUndefined();
    });

    it('does not produce advancedQuery when value is whitespace only', () => {
        const filter = makeFieldFilterSet({ identifier: '   ' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBeUndefined();
    });

    it('does not produce advancedQuery when multi-field key is absent', () => {
        const filter = makeFieldFilterSet({}, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBeUndefined();
    });

    it('trims surrounding whitespace from the search value', () => {
        const filter = makeFieldFilterSet({ identifier: '  acc123  ' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe("(accessionVersion.regex='(?i)acc123' or submissionId.regex='(?i)acc123')");
    });

    it('escapes single quotes so LAPIS query string literals remain valid', () => {
        const filter = makeFieldFilterSet({ identifier: "O'Connor" }, [], [identifierMfs]);
        const params = filter.toApiParams();
        // The single quote inside the value must be escaped as \' in the query
        expect(params.advancedQuery).toBe(
            "(accessionVersion.regex='(?i)O[\\']Connor' or submissionId.regex='(?i)O[\\']Connor')",
        );
    });

    it('escapes regex special characters in search values', () => {
        const filter = makeFieldFilterSet({ identifier: 'test.value' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe(
            "(accessionVersion.regex='(?i)test\\\\.value' or submissionId.regex='(?i)test\\\\.value')",
        );
    });

    it('escapes backslashes so LAPIS string literals remain valid', () => {
        const filter = makeFieldFilterSet({ identifier: 'test\\value' }, [], [identifierMfs]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe(
            "(accessionVersion.regex='(?i)test\\\\\\\\value' or submissionId.regex='(?i)test\\\\\\\\value')",
        );
    });

    it('combines multiple active multi-field searches with "and"', () => {
        const contributorMfs: MultiFieldSearch = {
            name: 'contributor',
            displayName: 'Contributor',
            fields: ['authors'],
        };
        const filter = makeFieldFilterSet(
            { identifier: 'acc123', contributor: 'Smith' },
            [],
            [identifierMfs, contributorMfs],
        );
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe(
            "(accessionVersion.regex='(?i)acc123' or submissionId.regex='(?i)acc123') and (authors.regex='(?i)Smith')",
        );
    });

    it('only produces advancedQuery for the active multi-field search when the other is empty', () => {
        const contributorMfs: MultiFieldSearch = {
            name: 'contributor',
            displayName: 'Contributor',
            fields: ['authors'],
        };
        const filter = makeFieldFilterSet(
            { identifier: 'acc123', contributor: '' },
            [],
            [identifierMfs, contributorMfs],
        );
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe("(accessionVersion.regex='(?i)acc123' or submissionId.regex='(?i)acc123')");
    });

    it('excludes multi-field search keys from the regular filter params', () => {
        const filter = makeFieldFilterSet(
            { identifier: 'test', country: 'Germany' },
            [{ name: 'country', type: 'string' as const }],
            [identifierMfs],
        );
        const params = filter.toApiParams();
        expect(params.identifier).toBeUndefined();
        expect(params.country).toBe('Germany');
    });
});

describe('FieldFilterSet — file list "has files" filter', () => {
    const rawReads: Metadata = {
        name: 'rawReads',
        displayName: 'Raw reads',
        type: 'string' as const,
        substringSearch: true,
        customDisplay: { type: 'fileList' },
    };

    it('turns the not-null sentinel into a !isNull advancedQuery clause', () => {
        const filter = makeFieldFilterSet({ rawReads: NOT_NULL_QUERY_VALUE }, [rawReads]);
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe('!isNull(rawReads)');
        expect(params.rawReads).toBeUndefined();
        expect(params['rawReads.regex']).toBeUndefined();
    });

    it('uses a substring regex when text is entered', () => {
        const filter = makeFieldFilterSet({ rawReads: 'fastq' }, [rawReads]);
        const params = filter.toApiParams();
        expect(params['rawReads.regex']).toBe('(?i)fastq');
        expect(params.advancedQuery).toBeUndefined();
    });

    it('combines !isNull with multi-field search clauses', () => {
        const filter = makeFieldFilterSet(
            { rawReads: NOT_NULL_QUERY_VALUE, identifier: 'abc' },
            [rawReads],
            [identifierMfs],
        );
        const params = filter.toApiParams();
        expect(params.advancedQuery).toBe(
            "(accessionVersion.regex='(?i)abc' or submissionId.regex='(?i)abc') and !isNull(rawReads)",
        );
    });

    it('does not treat the sentinel specially on non-file fields', () => {
        const filter = makeFieldFilterSet({ country: NOT_NULL_QUERY_VALUE }, [
            { name: 'country', type: 'string' as const },
        ]);
        const params = filter.toApiParams();
        expect(params.country).toBe(NOT_NULL_QUERY_VALUE);
        expect(params.advancedQuery).toBeUndefined();
    });

    it('shows the not-null sentinel as "present" in display strings', () => {
        const filter = makeFieldFilterSet({ rawReads: NOT_NULL_QUERY_VALUE }, [rawReads]);
        expect(filter.toDisplayStrings().get('rawReads')).toEqual(['Raw reads', 'present']);
    });
});

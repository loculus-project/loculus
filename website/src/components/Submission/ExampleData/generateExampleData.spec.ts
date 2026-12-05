import { describe, expect, test } from 'vitest';

import { generateExampleData, type ExampleReference } from './generateExampleData.ts';
import { runPreflight, type PreflightField } from '../Preflight/preflight.ts';

const now = new Date('2026-12-05T00:00:00Z');

const fields: PreflightField[] = [
    { name: 'id', displayName: 'ID', required: true, noEdit: true },
    { name: 'sampleCollectionDate', displayName: 'Collection date', required: true, inputType: 'date' },
    {
        name: 'geoLocCountry',
        displayName: 'Country',
        required: true,
        options: [{ name: 'Switzerland' }, { name: 'Brazil' }, { name: 'Germany' }],
    },
    { name: 'host', displayName: 'Host', required: true, example: 'Aedes aegypti' },
    { name: 'depthOfCoverage', displayName: 'Depth of coverage', inputType: 'int', desired: true },
    { name: 'breadthOfCoverage', displayName: 'Breadth of coverage', inputType: 'float', desired: true },
    { name: 'hostAge', displayName: 'Host age', inputType: 'int' },
    { name: 'authors', displayName: 'Authors', desired: true },
    { name: 'cultureId', displayName: 'Culture ID', example: 'Plate7-1124' },
];

const singleSegment: ExampleReference[] = [{ segment: 'main', sequence: 'ACGT'.repeat(50) }];
const threeSegments: ExampleReference[] = [
    { segment: 'L', sequence: 'ACGT'.repeat(30) },
    { segment: 'M', sequence: 'GGCC'.repeat(20) },
    { segment: 'S', sequence: 'TTAA'.repeat(10) },
];

function preflight(
    data: ReturnType<typeof generateExampleData>,
    fieldList: PreflightField[],
    maxSequencesPerEntry: number,
) {
    return runPreflight({
        fields: fieldList,
        metadataText: data.metadataTsv,
        sequenceFile:
            data.fasta === undefined
                ? undefined
                : { name: 'example_sequences.fasta', bytes: new TextEncoder().encode(data.fasta) },
        maxSequencesPerEntry,
        action: 'submit',
        now,
    });
}

describe('generateExampleData', () => {
    test('a batch without planted mistakes passes the preflight', () => {
        const data = generateExampleData(fields, singleSegment, { count: 20, mistakeShare: 0, now });

        const result = preflight(data, fields, 1);

        expect(result.issues).toEqual([]);
        expect(result.rowCount).toBe(20);
        expect(result.sequenceCount).toBe(20);
        expect(data.planted).toEqual([]);
        expect(data.metadataTsv.split('\n')[0].split('\t')).toEqual([
            'id',
            'sampleCollectionDate',
            'geoLocCountry',
            'host',
            'depthOfCoverage',
            'breadthOfCoverage',
            'authors',
        ]);
    });

    test('planted mistakes show up as one preflight group per kind, on the planted rows', () => {
        const data = generateExampleData(fields, singleSegment, { count: 40, mistakeShare: 0.5, now, seed: 7 });

        const result = preflight(data, fields, 1);

        expect(data.planted.map((p) => [p.kind, p.field, p.rows.length])).toEqual([
            ['misspelledOption', 'geoLocCountry', 5],
            ['notAnInteger', 'depthOfCoverage', 5],
            ['notANumber', 'breadthOfCoverage', 5],
            ['futureDate', 'sampleCollectionDate', 5],
        ]);
        expect(result.groups).toHaveLength(4);
        for (const mistake of data.planted) {
            const group = result.groups.find((g) => g.fields.includes(mistake.field));
            expect(group, mistake.kind).toBeDefined();
            expect(group!.entries.map((entry) => entry.row).sort((a, b) => a - b)).toEqual(mistake.rows);
        }
        const misspelled = result.groups.find((g) => g.fields.includes('geoLocCountry'))!;
        expect(misspelled.template).toContain('not in list of accepted options');
    });

    test('multi-segment organisms get a fastaIds column and one sequence per segment', () => {
        const withFastaIds: PreflightField[] = [...fields, { name: 'fastaIds', displayName: 'FASTA IDs' }];
        const data = generateExampleData(withFastaIds, threeSegments, { count: 5, mistakeShare: 0, now });

        const result = preflight(data, withFastaIds, 3);

        expect(result.issues).toEqual([]);
        expect(result.sequenceCount).toBe(15);
        expect(data.metadataTsv.split('\n')[1].split('\t')[1]).toBe('example_001_L example_001_M example_001_S');
        expect(data.fasta).toContain('>example_003_S\n');
    });

    test('sequences differ from the reference by a few substitutions', () => {
        const data = generateExampleData(fields, singleSegment, { count: 3, mistakeShare: 0, now, seed: 3 });
        const sequences = data.fasta!.split('\n').filter((line) => line !== '' && !line.startsWith('>'));

        for (const sequence of sequences) {
            expect(sequence).toHaveLength(singleSegment[0].sequence.length);
            const differences = sequence.split('').filter((base, i) => base !== singleSegment[0].sequence[i]).length;
            expect(differences).toBeGreaterThan(0);
            expect(differences).toBeLessThanOrEqual(5);
        }
    });

    test('organisms without sequences get no FASTA, and the same seed gives the same batch', () => {
        const first = generateExampleData(fields, [], { count: 4, mistakeShare: 0.5, now, seed: 11 });
        const second = generateExampleData(fields, [], { count: 4, mistakeShare: 0.5, now, seed: 11 });

        expect(first.fasta).toBeUndefined();
        expect(second).toEqual(first);
    });
});

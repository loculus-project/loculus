import * as fflate from 'fflate';
import { describe, expect, test } from 'vitest';

import { runPreflight, type PreflightField, type PreflightInput } from './preflight.ts';

const fields: PreflightField[] = [
    { name: 'id', displayName: 'ID', required: true, noEdit: true },
    // As in the chart: the output field is a string, preprocessing parses the input as a date
    {
        name: 'sampleCollectionDate',
        displayName: 'Collection date',
        required: true,
        metadataType: 'string',
        inputType: 'date',
    },
    {
        name: 'geoLocCountry',
        displayName: 'Country',
        required: true,
        options: [{ name: 'Switzerland' }, { name: 'Brazil' }],
    },
    {
        name: 'sequencingInstrument',
        displayName: 'Sequencing instrument',
        options: [{ name: 'Illumina MiSeq' }, { name: 'Illumina NovaSeq 6000' }, { name: 'Oxford Nanopore MinION' }],
    },
    { name: 'depthOfCoverage', displayName: 'Depth of coverage', metadataType: 'int' },
    { name: 'hostNameScientific', displayName: 'Host' },
];

const encode = (text: string) => new TextEncoder().encode(text);

function tsv(rows: string[][]) {
    return rows.map((row) => row.join('\t')).join('\n');
}

function fasta(ids: string[]) {
    return ids.map((id) => `>${id} some description\nACGTACGTNN\n`).join('');
}

const ids = Array.from({ length: 26 }, (_, i) => `sample_${String(i + 1).padStart(2, '0')}`);

function input(overrides: Partial<PreflightInput>): PreflightInput {
    return {
        fields,
        metadataText: '',
        maxSequencesPerEntry: 1,
        action: 'submit',
        now: new Date('2026-12-01T12:00:00Z'),
        ...overrides,
    };
}

describe('runPreflight', () => {
    test('reports the FASTA ID, instrument and date problems of a 26-row batch in one pass', () => {
        // A first-time batch with three independent mistakes, each of which costs a full submission round today:
        // FASTA headers that carry a prefix the metadata lacks, an instrument name that is not an accepted option,
        // and dates in DD/MM/YYYY format.
        const metadataText = tsv([
            ['id', 'sampleCollectionDate', 'geoLocCountry', 'sequencingInstrument', 'hostNameScientific'],
            ...ids.map((id) => [id, '02/02/2024', 'switzerland', 'MiSeq', 'human']),
        ]);
        const result = runPreflight(
            input({
                metadataText,
                sequenceFile: { name: 'seqs.fasta', bytes: encode(fasta(ids.map((id) => `hCoV/${id}`))) },
            }),
        );

        const summary = result.groups.map((group) => ({
            severity: group.severity,
            fields: group.fields,
            count: group.entries.length,
            template: group.template,
        }));
        expect(summary).toHaveLength(4);
        expect(summary).toEqual(
            expect.arrayContaining([
                {
                    severity: 'error',
                    fields: ['id'],
                    count: 26,
                    template: "Metadata file contains FASTA ID '…' that is not present in the sequence file.",
                },
                {
                    severity: 'error',
                    fields: ['sampleCollectionDate'],
                    count: 26,
                    template: 'Metadata field sampleCollectionDate: Date format is not recognized.',
                },
                {
                    severity: 'error',
                    fields: ['sequence file'],
                    count: 26,
                    template: "Sequence file contains FASTA ID '…' that is not present in the metadata file.",
                },
                {
                    severity: 'error',
                    fields: ['sequencingInstrument'],
                    count: 26,
                    template: "Metadata field sequencingInstrument:'…' - not in list of accepted options.",
                },
            ]),
        );

        const instrument = result.groups.find((group) => group.fields[0] === 'sequencingInstrument')!;
        expect(instrument.valueCounts).toEqual([{ value: 'MiSeq', count: 26, suggestion: 'Illumina MiSeq' }]);
        expect(instrument.hint).toContain('Illumina NovaSeq 6000');

        const fastaOnly = result.groups.find((group) => group.template.startsWith('Sequence file contains FASTA ID'))!;
        expect(fastaOnly.hint).toBe(
            "26 FASTA IDs are metadata IDs that start with 'hCoV/'. Remove that from the FASTA headers, or use the full FASTA IDs as IDs in the metadata.",
        );

        const date = result.groups.find((group) => group.fields[0] === 'sampleCollectionDate')!;
        expect(date.valueCounts).toEqual([{ value: '02/02/2024', count: 26 }]);

        // Option matching is case-insensitive, as in preprocessing; the host needs the taxonomy service and is not checked
        expect(result.groups.some((group) => group.fields.includes('geoLocCountry'))).toBe(false);
        expect(result.groups.some((group) => group.fields.includes('hostNameScientific'))).toBe(false);
    });

    test('a corrected batch passes', () => {
        const metadataText = tsv([
            ['id', 'sampleCollectionDate', 'geoLocCountry', 'sequencingInstrument'],
            ...ids.map((id) => [id, '2024-02-02', 'Switzerland', 'illumina miseq']),
        ]);
        const result = runPreflight(
            input({
                metadataText,
                sequenceFile: { name: 'seqs.fasta.gz', bytes: fflate.gzipSync(encode(fasta(ids))) },
            }),
        );
        expect(result.groups).toEqual([]);
        expect(result.rowCount).toBe(26);
        expect(result.sequenceCount).toBe(26);
    });

    test('headers: did-you-mean for unknown columns, missing ID and required columns', () => {
        const metadataText = tsv([
            ['sample id', 'Collection date', 'Depth of coverage'],
            ['a', '2024', '46.5'],
        ]);
        const result = runPreflight(input({ metadataText }));
        const messages = result.groups.map((group) => group.exampleMessage);
        expect(messages).toContain("The metadata file does not contain either header 'id' or 'submissionId'.");
        expect(messages).toContain('Metadata field `geoLocCountry` is required.');
        const unknown = result.groups.find((group) => group.template.startsWith('Column'))!;
        expect(unknown.severity).toBe('warning');
        expect(unknown.valueCounts).toEqual(
            expect.arrayContaining([
                { value: 'Collection date', count: 1, suggestion: 'sampleCollectionDate' },
                { value: 'Depth of coverage', count: 1, suggestion: 'depthOfCoverage' },
            ]),
        );
    });

    test('values: types, future and impossible dates, duplicate and empty IDs', () => {
        const metadataText = tsv([
            ['id', 'sampleCollectionDate', 'geoLocCountry', 'depthOfCoverage'],
            ['a', '2099-01-01', 'Brazil', '46.5'],
            ['a', '2024-02-30', 'Brazil', '100x'],
            ['', '2024-13', 'Brazil', '12'],
            ['b c', '31.12.2023', '', '12'],
        ]);
        const result = runPreflight(input({ metadataText }));
        const byMessage = new Map(result.groups.map((group) => [group.template, group]));

        expect(byMessage.get("Metadata field sampleCollectionDate:'…' is in the future.")?.entries).toHaveLength(1);
        const badDate = byMessage.get('Metadata field sampleCollectionDate: Date format is not recognized.')!;
        expect(badDate.valueCounts.map((v) => v.value).sort()).toEqual(['2024-02-30', '2024-13', '31.12.2023']);
        expect(badDate.valueCounts.find((v) => v.value === '31.12.2023')?.suggestion).toBe('2023-12-31');
        const badInt = byMessage.get('Invalid int value: … for field depthOfCoverage.')!;
        expect(badInt.valueCounts.map((v) => v.value).sort()).toEqual(['100x', '46.5']);
        expect(byMessage.get("Metadata file contains at least one duplicate submissionId: '…'.")?.entries).toHaveLength(
            1,
        );
        expect(byMessage.has('The ID is empty.')).toBe(true);
        expect(
            result.groups.find((group) => group.fields[0] === 'geoLocCountry' && group.template.includes('required'))
                ?.entries,
        ).toHaveLength(1);
        expect([...byMessage.keys()].some((template) => template.includes('contains whitespace'))).toBe(true);
    });

    test('sequence file type sniffing', () => {
        const metadataText = tsv([
            ['id', 'sampleCollectionDate', 'geoLocCountry'],
            ...ids.map((id) => [id, '2024', 'Brazil']),
        ]);
        const check = (name: string, bytes: Uint8Array) =>
            runPreflight(input({ metadataText, sequenceFile: { name, bytes } })).groups.map((g) => g.exampleMessage);

        const docx = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00]);
        expect(check('sequences.fasta', docx)[0]).toContain('ZIP archive or an Office document');

        const doubleGzip = fflate.gzipSync(fflate.gzipSync(encode(fasta(ids))));
        expect(check('sequences.fasta.gz', doubleGzip)[0]).toContain('compressed twice');

        expect(check('sequences.fasta.gz', encode(fasta(ids)))[0]).toContain('is not gzip-compressed');
        expect(check('sequences.fasta', encode('ACGT\n'))[0]).toContain('does not start with a FASTA header');
        expect(check('sequences.fasta', encode('>a\nACéGT\n'))[0]).toContain('invalid character');
    });

    test('multi-segment: FASTA IDs per segment without a fastaIds column get a hint', () => {
        const metadataText = tsv([
            ['id', 'sampleCollectionDate', 'geoLocCountry'],
            ['s1', '2024', 'Brazil'],
        ]);
        const result = runPreflight(
            input({
                metadataText,
                maxSequencesPerEntry: 3,
                sequenceFile: { name: 's.fasta', bytes: encode(fasta(['s1_L', 's1_M', 's1_S'])) },
            }),
        );
        expect(result.groups.every((group) => group.hint?.includes("Add a 'fastaIds' column"))).toBe(true);

        const withFastaIds = runPreflight(
            input({
                fields: [...fields, { name: 'fastaIds', displayName: 'FASTA IDs' }],
                metadataText: tsv([
                    ['id', 'fastaIds', 'sampleCollectionDate', 'geoLocCountry'],
                    ['s1', 's1_L s1_M s1_S', '2024', 'Brazil'],
                ]),
                maxSequencesPerEntry: 3,
                sequenceFile: { name: 's.fasta', bytes: encode(fasta(['s1_L', 's1_M', 's1_S'])) },
            }),
        );
        expect(withFastaIds.groups).toEqual([]);
    });
});

import { render, screen } from '@testing-library/react';
import { describe, expect, test } from 'vitest';

import { PreflightPanel } from './PreflightPanel.tsx';
import type { PreflightField } from './preflight.ts';
import { RawFile } from '../FileUpload/fileProcessing.ts';

const fields: PreflightField[] = [
    { name: 'id', displayName: 'ID', required: true },
    { name: 'sampleCollectionDate', displayName: 'Collection date', metadataType: 'date' },
    { name: 'sequencingInstrument', displayName: 'Sequencing instrument', options: [{ name: 'Illumina MiSeq' }] },
];

const file = (content: string, name: string) => new RawFile(new File([content], name));

describe('PreflightPanel', () => {
    test('lists every problem of the picked files, grouped, with suggestions', async () => {
        const metadata = [
            'id\tsampleCollectionDate\tsequencingInstrument',
            'a\t02/02/2024\tMiSeq',
            'b\t13/02/2024\tMiSeq',
        ];
        render(
            <PreflightPanel
                fields={fields}
                metadataFile={file(metadata.join('\n'), 'metadata.tsv')}
                sequenceFile={file('>a\nACGT\n>x\nACGT\n', 'sequences.fasta')}
                columnMapping={null}
                maxSequencesPerEntry={1}
                action='submit'
            />,
        );

        expect(await screen.findAllByTestId('issue-group')).toHaveLength(4);
        expect(screen.getByTestId('preflight').textContent).toContain('4 problems found in 2 rows');
        expect(screen.getByText('Sequencing instrument')).toBeVisible();
        expect(screen.getByText('Illumina MiSeq')).toBeVisible();
        expect(screen.getByText('2024-02-13')).toBeVisible();
    });

    test('says so when nothing is wrong', async () => {
        render(
            <PreflightPanel
                fields={fields}
                metadataFile={file('id\tsampleCollectionDate\na\t2024-02\n', 'metadata.tsv')}
                sequenceFile={file('>a\nACGT\n', 'sequences.fasta')}
                columnMapping={null}
                maxSequencesPerEntry={1}
                action='submit'
            />,
        );
        expect(await screen.findByText(/no problems found/)).toBeVisible();
    });
});

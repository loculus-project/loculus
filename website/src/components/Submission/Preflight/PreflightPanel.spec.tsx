import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { describe, expect, test, vi } from 'vitest';

import { PreflightPanel } from './PreflightPanel.tsx';
import type { PreflightField } from './preflight.ts';
import type { ColumnMapping } from '../FileUpload/ColumnMapping.ts';
import { type ProcessedFile, RawFile } from '../FileUpload/fileProcessing.ts';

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

    test('fixes a group in the browser, checks again and offers the corrected file', async () => {
        const metadata = [
            'id\tsampleCollectionDate\tsequencingInstrument',
            'a\t2024-02-01\tMiSeq',
            'b\t2024-02-02\tmiseq',
        ];
        const original = file(metadata.join('\n'), 'metadata.tsv');
        const replaced = vi.fn<(file: ProcessedFile, mapping: ColumnMapping | null) => void>();

        const Harness = () => {
            const [metadataFile, setMetadataFile] = useState<ProcessedFile>(original);
            return (
                <PreflightPanel
                    fields={fields}
                    metadataFile={metadataFile}
                    sequenceFile={undefined}
                    columnMapping={null}
                    maxSequencesPerEntry={1}
                    action='submit'
                    onMetadataReplaced={(newFile, mapping) => {
                        replaced(newFile, mapping);
                        setMetadataFile(newFile);
                    }}
                />
            );
        };
        render(<Harness />);

        await userEvent.click(await screen.findByRole('button', { name: 'Fix all 2…' }));
        expect(screen.getByTestId('bulk-edit-suggestions').textContent).toContain('Illumina MiSeq');
        await userEvent.click(screen.getByRole('button', { name: 'Preview changes' }));
        const preview = screen.getByTestId('bulk-edit-preview');
        expect(within(preview).getByText('2')).toBeVisible();
        await userEvent.click(within(preview).getByRole('button', { name: 'Apply to 2 rows' }));

        expect(await screen.findByText(/no problems found/)).toBeVisible();
        expect(replaced).toHaveBeenCalledTimes(1);
        const [corrected, mapping] = replaced.mock.calls[0];
        expect(mapping).toBeNull();
        expect(corrected.handle().name).toBe('metadata.corrected.tsv');
        expect(await corrected.text()).toContain('b\t2024-02-02\tIllumina MiSeq');
        expect(screen.getByTestId('preflight-edits').textContent).toContain('Sequencing instrument: 2 rows');

        await userEvent.click(screen.getByRole('button', { name: 'Undo edits' }));
        expect(replaced).toHaveBeenLastCalledWith(original, null);
        expect(await screen.findByRole('button', { name: 'Fix all 2…' })).toBeVisible();
    });
});

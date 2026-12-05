import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, test, vi } from 'vitest';

import { ExampleDataLoader } from './ExampleDataLoader.tsx';
import type { ProcessedFile } from '../FileUpload/fileProcessing.ts';
import type { PreflightField } from '../Preflight/preflight.ts';

const fields: PreflightField[] = [
    { name: 'id', required: true },
    { name: 'geoLocCountry', required: true, options: [{ name: 'Switzerland' }, { name: 'Brazil' }] },
    { name: 'sampleCollectionDate', required: true, inputType: 'date' },
];

describe('ExampleDataLoader', () => {
    test('loads the chosen number of entries as metadata and sequence files', async () => {
        const onLoad =
            vi.fn<(files: { metadataFile: ProcessedFile; sequenceFile: ProcessedFile | undefined }) => void>();
        render(
            <ExampleDataLoader
                fields={fields}
                references={[{ segment: 'main', sequence: 'ACGTACGTACGT' }]}
                enableConsensusSequences={true}
                onLoad={onLoad}
            />,
        );

        const count = screen.getByLabelText('Number of example entries');
        await userEvent.clear(count);
        await userEvent.type(count, '7');
        await userEvent.selectOptions(screen.getByLabelText('Share of entries with mistakes'), 'no mistakes');
        await userEvent.click(screen.getByRole('button', { name: 'Load example data' }));

        const { metadataFile, sequenceFile } = onLoad.mock.calls[0][0];
        expect((await metadataFile.text()).trim().split('\n')).toHaveLength(8);
        expect((await sequenceFile!.text()).match(/^>/gm)).toHaveLength(7);
        expect(metadataFile.inner().name).toBe('example_metadata.tsv');
        expect(screen.getByText('Loaded 7 example entries.')).toBeVisible();
    });

    test('sends no sequence file when the organism takes no sequences', async () => {
        const onLoad =
            vi.fn<(files: { metadataFile: ProcessedFile; sequenceFile: ProcessedFile | undefined }) => void>();
        render(
            <ExampleDataLoader
                fields={fields}
                references={[{ segment: 'main', sequence: 'ACGT' }]}
                enableConsensusSequences={false}
                onLoad={onLoad}
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: 'Load example data' }));

        expect(onLoad.mock.calls[0][0].sequenceFile).toBeUndefined();
    });
});

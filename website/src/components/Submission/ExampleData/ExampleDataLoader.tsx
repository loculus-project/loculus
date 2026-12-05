import { useState, type FC } from 'react';

import { generateExampleData, type ExampleReference } from './generateExampleData.ts';
import { Button } from '../../common/Button';
import { RawFile, type ProcessedFile } from '../FileUpload/fileProcessing.ts';
import type { PreflightField } from '../Preflight/preflight.ts';

export type ExampleDataConfig = { fields: PreflightField[]; references: ExampleReference[] };

const MISTAKE_SHARES = [
    { label: 'no mistakes', value: 0 },
    { label: '25% with mistakes', value: 0.25 },
    { label: '50% with mistakes', value: 0.5 },
] as const;
const MAX_ENTRIES = 2000;

type ExampleDataLoaderProps = ExampleDataConfig & {
    enableConsensusSequences: boolean;
    onLoad: (files: { metadataFile: ProcessedFile; sequenceFile: ProcessedFile | undefined }) => void;
};

/**
 * Fills the upload with generated entries for this organism: valid values from the organism config, sequences from
 * the reference with a few substitutions, and optionally planted mistakes. Only shown on dev and preview instances.
 */
export const ExampleDataLoader: FC<ExampleDataLoaderProps> = ({
    fields,
    references,
    enableConsensusSequences,
    onLoad,
}) => {
    const [countText, setCountText] = useState('20');
    const count = Math.min(MAX_ENTRIES, Math.max(1, parseInt(countText, 10) || 1));
    const [mistakeShare, setMistakeShare] = useState<number>(0.25);
    const [loaded, setLoaded] = useState<string | undefined>(undefined);

    const load = () => {
        const batch = Math.floor(Math.random() * 1e6);
        const data = generateExampleData(fields, enableConsensusSequences ? references : [], {
            count,
            mistakeShare,
            seed: batch,
            idPrefix: `example${batch.toString(36)}`,
        });
        const file = (content: string, name: string, type: string) =>
            new RawFile(new File([new Blob([content], { type })], name, { type }));
        onLoad({
            metadataFile: file(data.metadataTsv, 'example_metadata.tsv', 'text/tab-separated-values'),
            sequenceFile:
                data.fasta === undefined ? undefined : file(data.fasta, 'example_sequences.fasta', 'text/plain'),
        });
        const plantedRows = data.planted.reduce((sum, mistake) => sum + mistake.rows.length, 0);
        setLoaded(
            `Loaded ${count} example entries` +
                (plantedRows > 0
                    ? `, ${plantedRows} with a planted mistake (${data.planted.map((m) => m.field).join(', ')}).`
                    : '.'),
        );
    };

    return (
        <div
            className='mt-5 p-3 border border-dashed border-gray-300 rounded text-xs text-gray-700'
            data-testid='example-data'
        >
            <div className='font-medium mb-1'>Example data (test instances only)</div>
            <div className='flex flex-wrap items-center gap-2'>
                <input
                    type='number'
                    min={1}
                    max={MAX_ENTRIES}
                    value={countText}
                    onChange={(event) => setCountText(event.target.value)}
                    className='w-20 h-7 rounded-sm border px-1'
                    aria-label='Number of example entries'
                />
                <select
                    value={mistakeShare}
                    onChange={(event) => setMistakeShare(Number(event.target.value))}
                    className='h-7 rounded-sm border px-1'
                    aria-label='Share of entries with mistakes'
                >
                    {MISTAKE_SHARES.map(({ label, value }) => (
                        <option key={value} value={value}>
                            {label}
                        </option>
                    ))}
                </select>
                <Button type='button' onClick={load} className='border rounded-sm px-2 h-7 bg-white hover:bg-gray-50'>
                    Load example data
                </Button>
            </div>
            {loaded !== undefined && <div className='mt-1 text-gray-500'>{loaded}</div>}
        </div>
    );
};

import { type FC, useEffect, useState } from 'react';

import { runPreflight, type PreflightEntry, type PreflightField, type PreflightResult } from './preflight.ts';
import { IssueGroupRow } from '../../ReviewPage/IssueGroupRow.tsx';
import type { ColumnMapping } from '../FileUpload/ColumnMapping.ts';
import type { ProcessedFile } from '../FileUpload/fileProcessing.ts';

/** Larger sequence files are not read into the browser for the preflight. */
const MAX_SEQUENCE_BYTES = 200 * 1024 * 1024;

type PreflightPanelProps = {
    fields: PreflightField[];
    metadataFile: ProcessedFile | undefined;
    sequenceFile: ProcessedFile | undefined;
    columnMapping: ColumnMapping | null;
    maxSequencesPerEntry: number;
    action: 'submit' | 'revise';
};

type State = { status: 'idle' } | { status: 'running' } | { status: 'done'; result: PreflightResult; skipped?: string };

export const PreflightPanel: FC<PreflightPanelProps> = ({
    fields,
    metadataFile,
    sequenceFile,
    columnMapping,
    maxSequencesPerEntry,
    action,
}) => {
    const [state, setState] = useState<State>({ status: 'idle' });
    const [expanded, setExpanded] = useState<string | undefined>(undefined);

    useEffect(() => {
        if (metadataFile === undefined) {
            setState({ status: 'idle' });
            return;
        }
        const run = { cancelled: false };
        setState({ status: 'running' });
        void (async () => {
            try {
                let metadata = metadataFile;
                if (columnMapping !== null) {
                    const mapped = await columnMapping.applyTo(metadataFile);
                    if (mapped.isOk()) metadata = mapped.value;
                }
                const metadataText = await metadata.text();
                const rawSequenceFile = sequenceFile?.handle();
                const tooLarge = rawSequenceFile !== undefined && rawSequenceFile.size > MAX_SEQUENCE_BYTES;
                const sequenceBytes =
                    rawSequenceFile === undefined || tooLarge
                        ? undefined
                        : { name: rawSequenceFile.name, bytes: new Uint8Array(await rawSequenceFile.arrayBuffer()) };
                const result = runPreflight({
                    fields,
                    metadataText,
                    sequenceFile: sequenceBytes,
                    maxSequencesPerEntry,
                    action,
                });
                if (!run.cancelled) {
                    setState({
                        status: 'done',
                        result,
                        skipped: tooLarge ? 'The sequence file is too large to check in the browser.' : undefined,
                    });
                }
            } catch {
                if (!run.cancelled) setState({ status: 'idle' });
            }
        })();
        return () => {
            run.cancelled = true;
        };
    }, [fields, metadataFile, sequenceFile, columnMapping, maxSequencesPerEntry, action]);

    if (state.status === 'idle') return null;
    if (state.status === 'running') {
        return (
            <div className='text-sm text-gray-600 py-2' data-testid='preflight'>
                Checking your files…
            </div>
        );
    }

    const { result, skipped } = state;
    const errorCount = result.groups.filter((group) => group.severity === 'error').length;
    const displayName = new Map(fields.map((field) => [field.name, field.displayName ?? field.name]));
    const fieldLabel = (names: string[]) => names.map((name) => displayName.get(name) ?? name).join(', ') || 'file';

    return (
        <div className='border border-slate-200 rounded-md my-3' data-testid='preflight'>
            <div className='px-3 py-2 bg-slate-50 text-sm text-gray-700'>
                {result.groups.length === 0 ? (
                    <span>
                        Checked {result.rowCount} row{result.rowCount === 1 ? '' : 's'}
                        {result.sequenceCount !== undefined && ` and ${result.sequenceCount} sequences`}: no problems
                        found. Host names, alignment and quality are checked after upload.
                    </span>
                ) : (
                    <span>
                        <span className='font-semibold'>{result.groups.length}</span> problem
                        {result.groups.length === 1 ? '' : 's'} found in {result.rowCount} row
                        {result.rowCount === 1 ? '' : 's'}
                        {errorCount > 0
                            ? '. Entries with errors will fail processing; fix them in your files and pick them again.'
                            : '.'}
                    </span>
                )}
                {skipped !== undefined && <div className='text-gray-500'>{skipped}</div>}
            </div>
            {result.groups.length > 0 && (
                <ul className='divide-y divide-slate-100'>
                    {result.groups.map((group) => (
                        <IssueGroupRow
                            key={group.key}
                            group={group}
                            fieldLabel={fieldLabel(group.fields)}
                            entryNoun={nounFor(group.entries[0])}
                            entryLabel={(entry) => (entry.kind === 'row' ? `${entry.id} (row ${entry.row})` : entry.id)}
                            isExpanded={expanded === group.key}
                            toggleExpanded={
                                group.entries.every((entry) => entry.kind === 'file')
                                    ? undefined
                                    : () => setExpanded(expanded === group.key ? undefined : group.key)
                            }
                        />
                    ))}
                </ul>
            )}
        </div>
    );
};

function nounFor(entry: PreflightEntry | undefined) {
    switch (entry?.kind) {
        case 'column':
            return 'column';
        case 'fastaId':
            return 'FASTA ID';
        case 'file':
            return 'file';
        default:
            return 'row';
    }
}

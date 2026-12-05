import { type FC, useEffect, useState } from 'react';

import { PreflightBulkEditDialog } from './PreflightBulkEditDialog.tsx';
import { correctedFileName, type MetadataTable, parseMetadataTable, serializeMetadataTable } from './editMetadata.ts';
import { runPreflight, type PreflightEntry, type PreflightField, type PreflightResult } from './preflight.ts';
import { IssueGroupRow } from '../../ReviewPage/IssueGroupRow.tsx';
import type { IssueGroup } from '../../ReviewPage/groupProcessingIssues.ts';
import { Button } from '../../common/Button';
import type { ColumnMapping } from '../FileUpload/ColumnMapping.ts';
import { type ProcessedFile, VirtualFile } from '../FileUpload/fileProcessing.ts';

/** Larger sequence files are not read into the browser for the preflight. */
const MAX_SEQUENCE_BYTES = 200 * 1024 * 1024;

type PreflightPanelProps = {
    fields: PreflightField[];
    metadataFile: ProcessedFile | undefined;
    sequenceFile: ProcessedFile | undefined;
    columnMapping: ColumnMapping | null;
    maxSequencesPerEntry: number;
    action: 'submit' | 'revise';
    /**
     * Called with the edited metadata when the user fixes problems here, and with the original file and column mapping
     * on undo. The edited file has the mapped column names, so it comes with no column mapping.
     * Without it, the panel only reports.
     */
    onMetadataReplaced?: (file: ProcessedFile, columnMapping: ColumnMapping | null) => void;
};

type State =
    | { status: 'idle' }
    | { status: 'running' }
    | { status: 'done'; result: PreflightResult; metadataText: string; skipped?: string };

/** Edits made in the panel since the user picked the metadata file. */
type Edits = {
    original: { file: ProcessedFile; columnMapping: ColumnMapping | null };
    current: ProcessedFile;
    descriptions: string[];
};

export const PreflightPanel: FC<PreflightPanelProps> = ({
    fields,
    metadataFile,
    sequenceFile,
    columnMapping,
    maxSequencesPerEntry,
    action,
    onMetadataReplaced,
}) => {
    const [state, setState] = useState<State>({ status: 'idle' });
    const [expanded, setExpanded] = useState<string | undefined>(undefined);
    const [edits, setEdits] = useState<Edits | undefined>(undefined);
    const [fixing, setFixing] = useState<{ group: IssueGroup<PreflightEntry>; table: MetadataTable } | undefined>(
        undefined,
    );

    // Picking another file (or removing it) ends the edits made in the panel
    useEffect(() => {
        if (edits !== undefined && metadataFile !== edits.current) setEdits(undefined);
    }, [metadataFile, edits]);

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
                        metadataText,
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

    const { result, skipped, metadataText } = state;
    const fieldNames = new Set(fields.map((field) => field.name));
    const isFixable = (group: IssueGroup<PreflightEntry>) =>
        onMetadataReplaced !== undefined &&
        metadataFile !== undefined &&
        group.fields.length === 1 &&
        fieldNames.has(group.fields[0]) &&
        group.entries.some((entry) => entry.kind === 'row');

    const applyEdit = (table: MetadataTable, description: string) => {
        if (onMetadataReplaced === undefined || metadataFile === undefined) return;
        const original = edits?.original ?? { file: metadataFile, columnMapping };
        const file = new VirtualFile(serializeMetadataTable(table), correctedFileName(original.file.handle().name));
        setEdits({ original, current: file, descriptions: [...(edits?.descriptions ?? []), description] });
        setFixing(undefined);
        onMetadataReplaced(file, null);
    };

    const undoEdits = () => {
        if (edits === undefined || onMetadataReplaced === undefined) return;
        setEdits(undefined);
        onMetadataReplaced(edits.original.file, edits.original.columnMapping);
    };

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
                            ? onMetadataReplaced !== undefined
                                ? '. Entries with errors will fail processing; fix them here or in your files.'
                                : '. Entries with errors will fail processing; fix them in your files and pick them again.'
                            : '.'}
                    </span>
                )}
                {skipped !== undefined && <div className='text-gray-500'>{skipped}</div>}
                {edits !== undefined && metadataFile === edits.current && (
                    <div className='mt-1 flex flex-wrap items-center gap-x-3' data-testid='preflight-edits'>
                        <span>
                            Edited in the browser ({edits.descriptions.join('; ')}). The corrected copy{' '}
                            <code>{edits.current.handle().name}</code> will be uploaded.
                        </span>
                        <Button
                            className='text-primary-600 hover:underline'
                            onClick={() => void downloadFile(edits.current)}
                        >
                            Download corrected metadata
                        </Button>
                        <Button className='text-primary-600 hover:underline' onClick={undoEdits}>
                            Undo edits
                        </Button>
                    </div>
                )}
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
                            onFix={
                                isFixable(group)
                                    ? () => setFixing({ group, table: parseMetadataTable(metadataText) })
                                    : undefined
                            }
                        />
                    ))}
                </ul>
            )}
            {fixing !== undefined && (
                <PreflightBulkEditDialog
                    group={fixing.group}
                    fields={fields}
                    table={fixing.table}
                    onApply={applyEdit}
                    onClose={() => setFixing(undefined)}
                />
            )}
        </div>
    );
};

async function downloadFile(file: ProcessedFile) {
    const blob = new Blob([await file.text()], { type: 'text/tab-separated-values' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = file.handle().name;
    link.click();
    URL.revokeObjectURL(url);
}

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

import { Zodios } from '@zodios/core';
import axios from 'axios';
import { type FC, useMemo, useState } from 'react';

import {
    type BulkEditChange,
    type BulkEditOperation,
    type BulkEditResult,
    parseSubmittedMetadataNdjson,
    planBulkEdit,
    runBulkEdit,
    summarizeChanges,
} from './bulkEdit.ts';
import type { IssueGroup } from './groupProcessingIssues.ts';
import { backendApi } from '../../services/backendApi.ts';
import { processedStatus } from '../../types/backend.ts';
import type { InputField } from '../../types/config.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { createAuthorizationHeader } from '../../utils/createAuthorizationHeader.ts';
import { BaseDialog } from '../common/BaseDialog.tsx';
import { Button } from '../common/Button';

type BulkEditDialogProps = {
    isOpen: boolean;
    onClose: () => void;
    onEdited: () => void;
    clientConfig: ClientConfig;
    organism: string;
    groupId: number;
    accessToken: string;
    inputFields: InputField[];
    /** When set, the edit is offered for the entries of this issue group, prefilled from it. */
    issueGroup: IssueGroup | undefined;
    /** Entries still being processed cannot be edited and are left out of the preview. */
    unprocessedCount: number;
};

type Phase =
    | { name: 'form' }
    | { name: 'preview'; changes: BulkEditChange[]; operation: BulkEditOperation }
    | { name: 'running'; done: number; total: number }
    | { name: 'finished'; result: BulkEditResult };

const PREVIEW_ROWS = 10;

export const BulkEditDialog: FC<BulkEditDialogProps> = (props) => {
    // Remount the form whenever the dialog opens for another issue group, so the prefill applies
    return props.isOpen ? <BulkEditDialogContent key={props.issueGroup?.key ?? 'all'} {...props} /> : null;
};

const BulkEditDialogContent: FC<BulkEditDialogProps> = ({
    onClose,
    onEdited,
    clientConfig,
    organism,
    groupId,
    accessToken,
    inputFields,
    issueGroup,
    unprocessedCount,
}) => {
    const editableFields = useMemo(() => inputFields.filter((field) => field.noEdit !== true), [inputFields]);
    const prefilledField = issueGroup?.fields
        .filter((name) => editableFields.some((field) => field.name === name))
        // A date annotation can name a derived field too; prefer the one the message mentions
        .sort(
            (a, b) => Number(issueGroup.exampleMessage.includes(b)) - Number(issueGroup.exampleMessage.includes(a)),
        )[0];
    const prefilledValue = issueGroup?.valueCounts[0]?.value;

    const [field, setField] = useState(prefilledField ?? (editableFields.length > 0 ? editableFields[0].name : ''));
    const [kind, setKind] = useState<BulkEditOperation['kind']>('replace');
    const [find, setFind] = useState(prefilledValue ?? '');
    const [replaceWith, setReplaceWith] = useState('');
    const [wholeValue, setWholeValue] = useState(true);
    const [caseSensitive, setCaseSensitive] = useState(false);
    const [onlyIssueGroup, setOnlyIssueGroup] = useState(issueGroup !== undefined);
    const [phase, setPhase] = useState<Phase>({ name: 'form' });
    const [loadError, setLoadError] = useState<string | undefined>(undefined);

    const selectedField = editableFields.find((f) => f.name === field);
    const operation: BulkEditOperation =
        kind === 'set'
            ? { kind, field, value: replaceWith }
            : { kind, field, find, replaceWith, wholeValue, caseSensitive };

    const headers = createAuthorizationHeader(accessToken);

    const preview = async () => {
        setLoadError(undefined);
        try {
            const response = await axios.get<string>(`${clientConfig.backendUrl}/${organism}/get-submitted-metadata`, {
                headers,
                params: { groupIdsFilter: groupId, statusesFilter: processedStatus, fields: field },
                responseType: 'text',
                transformResponse: (data: string) => data,
            });
            let values = parseSubmittedMetadataNdjson(response.data, field);
            if (onlyIssueGroup && issueGroup !== undefined) {
                const inGroup = new Set(issueGroup.entries.map((entry) => `${entry.accession}.${entry.version}`));
                values = values.filter((value) => inGroup.has(`${value.accession}.${value.version}`));
            }
            setPhase({ name: 'preview', changes: planBulkEdit(values, operation), operation });
        } catch (error) {
            setLoadError(error instanceof Error ? error.message : String(error));
        }
    };

    const apply = async (changes: BulkEditChange[], plannedOperation: BulkEditOperation) => {
        const api = new Zodios(clientConfig.backendUrl, backendApi);
        setPhase({ name: 'running', done: 0, total: changes.length });
        const result = await runBulkEdit(
            changes,
            plannedOperation,
            {
                getDataToEdit: ({ accession, version }) =>
                    api.getDataToEdit({ headers, params: { organism, accession, version: version.toString() } }),
                submitEditedData: (data) => api.submitReviewedSequence(data, { headers, params: { organism } }),
            },
            { onProgress: (done, total) => setPhase({ name: 'running', done, total }) },
        );
        setPhase({ name: 'finished', result });
        onEdited();
    };

    const fieldLabel = selectedField?.displayName ?? field;

    return (
        <BaseDialog title='Edit many sequences at once' isOpen={true} onClose={onClose} className='max-w-2xl'>
            {phase.name === 'form' && (
                <div className='flex flex-col gap-3 text-sm' data-testid='bulk-edit-form'>
                    {issueGroup !== undefined && (
                        <div className='bg-slate-50 p-2 rounded'>
                            <div className='text-gray-500'>
                                Issue in {issueGroup.entries.length} sequence
                                {issueGroup.entries.length === 1 ? '' : 's'}:
                            </div>
                            <div>{issueGroup.exampleMessage}</div>
                        </div>
                    )}
                    <label className='flex flex-col gap-1'>
                        <span className='font-semibold'>Field</span>
                        <select value={field} onChange={(e) => setField(e.target.value)} className='border rounded p-1'>
                            {editableFields.map((f) => (
                                <option key={f.name} value={f.name}>
                                    {f.displayName ?? f.name}
                                </option>
                            ))}
                        </select>
                    </label>
                    {selectedField?.options !== undefined && (
                        <div className='text-xs text-gray-500'>
                            Accepted values: {selectedField.options.map((option) => option.name).join(', ')}
                        </div>
                    )}
                    <div className='flex gap-4'>
                        <label>
                            <input
                                type='radio'
                                checked={kind === 'replace'}
                                onChange={() => setKind('replace')}
                                className='mr-1'
                            />
                            Find and replace
                        </label>
                        <label>
                            <input
                                type='radio'
                                checked={kind === 'set'}
                                onChange={() => setKind('set')}
                                className='mr-1'
                            />
                            Set to a value
                        </label>
                    </div>
                    {kind === 'replace' && (
                        <>
                            <label className='flex flex-col gap-1'>
                                <span className='font-semibold'>Find</span>
                                <input
                                    value={find}
                                    onChange={(e) => setFind(e.target.value)}
                                    className='border rounded p-1'
                                    aria-label='Find'
                                />
                            </label>
                            <div className='flex gap-4'>
                                <label>
                                    <input
                                        type='checkbox'
                                        checked={wholeValue}
                                        onChange={() => setWholeValue(!wholeValue)}
                                        className='mr-1'
                                    />
                                    Match the whole value
                                </label>
                                <label>
                                    <input
                                        type='checkbox'
                                        checked={caseSensitive}
                                        onChange={() => setCaseSensitive(!caseSensitive)}
                                        className='mr-1'
                                    />
                                    Case sensitive
                                </label>
                            </div>
                        </>
                    )}
                    <label className='flex flex-col gap-1'>
                        <span className='font-semibold'>{kind === 'replace' ? 'Replace with' : 'New value'}</span>
                        <input
                            value={replaceWith}
                            onChange={(e) => setReplaceWith(e.target.value)}
                            className='border rounded p-1'
                            aria-label={kind === 'replace' ? 'Replace with' : 'New value'}
                            list='bulk-edit-options'
                        />
                        {selectedField?.options !== undefined && (
                            <datalist id='bulk-edit-options'>
                                {selectedField.options.map((option) => (
                                    <option key={option.name} value={option.name} />
                                ))}
                            </datalist>
                        )}
                    </label>
                    {issueGroup !== undefined && (
                        <label>
                            <input
                                type='checkbox'
                                checked={onlyIssueGroup}
                                onChange={() => setOnlyIssueGroup(!onlyIssueGroup)}
                                className='mr-1'
                            />
                            Only the {issueGroup.entries.length} sequences with this issue (otherwise all processed
                            sequences of the group)
                        </label>
                    )}
                    {loadError !== undefined && <div className='text-red-600'>Could not load values: {loadError}</div>}
                    <div className='flex justify-end gap-2'>
                        <Button className='border rounded-md px-3 py-1' onClick={onClose}>
                            Cancel
                        </Button>
                        <Button
                            className='border rounded-md px-3 py-1 bg-primary-600 text-white disabled:opacity-50'
                            disabled={field === '' || (kind === 'replace' && find === '')}
                            onClick={() => void preview()}
                        >
                            Preview changes
                        </Button>
                    </div>
                </div>
            )}
            {phase.name === 'preview' && (
                <div className='flex flex-col gap-3 text-sm' data-testid='bulk-edit-preview'>
                    {phase.changes.length === 0 ? (
                        <div>No sequence would change. Check the field and the value to find.</div>
                    ) : (
                        <>
                            <div>
                                <span className='font-semibold'>{phase.changes.length}</span> sequence
                                {phase.changes.length === 1 ? '' : 's'} will change in <b>{fieldLabel}</b>:
                            </div>
                            <table className='text-left'>
                                <thead>
                                    <tr className='text-gray-500'>
                                        <th className='pr-4'>Before</th>
                                        <th className='pr-4'>After</th>
                                        <th>Sequences</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {summarizeChanges(phase.changes)
                                        .slice(0, PREVIEW_ROWS)
                                        .map(({ before, after, count }) => (
                                            <tr key={JSON.stringify([before, after])}>
                                                <td className='pr-4'>
                                                    <code>{before === '' ? '(empty)' : before}</code>
                                                </td>
                                                <td className='pr-4'>
                                                    <code>{after === '' ? '(empty)' : after}</code>
                                                </td>
                                                <td>{count}</td>
                                            </tr>
                                        ))}
                                </tbody>
                            </table>
                            <div className='text-gray-500'>
                                Each edited sequence is processed again; its errors and warnings update when that is
                                done.
                            </div>
                        </>
                    )}
                    {unprocessedCount > 0 && (
                        <div className='text-yellow-700'>
                            {unprocessedCount} sequence{unprocessedCount === 1 ? ' is' : 's are'} still being processed
                            and not included. Run the edit again once processing is done.
                        </div>
                    )}
                    <div className='flex justify-end gap-2'>
                        <Button className='border rounded-md px-3 py-1' onClick={() => setPhase({ name: 'form' })}>
                            Back
                        </Button>
                        {phase.changes.length > 0 && (
                            <Button
                                className='border rounded-md px-3 py-1 bg-primary-600 text-white'
                                onClick={() => void apply(phase.changes, phase.operation)}
                            >
                                Apply to {phase.changes.length} sequence{phase.changes.length === 1 ? '' : 's'}
                            </Button>
                        )}
                    </div>
                </div>
            )}
            {phase.name === 'running' && (
                <div className='flex flex-col gap-2 text-sm' data-testid='bulk-edit-running'>
                    <div>
                        Editing {phase.done} of {phase.total}…
                    </div>
                    <progress value={phase.done} max={phase.total} className='w-full' />
                </div>
            )}
            {phase.name === 'finished' && (
                <div className='flex flex-col gap-2 text-sm' data-testid='bulk-edit-finished'>
                    <div>
                        Edited <b>{phase.result.edited.length}</b> sequence{phase.result.edited.length === 1 ? '' : 's'}
                        .
                        {phase.result.skipped.length > 0 &&
                            ` Skipped ${phase.result.skipped.length} (no longer awaiting review, or already changed).`}
                    </div>
                    {phase.result.failed.length > 0 && (
                        <div className='text-red-600'>
                            {phase.result.failed.length} failed:
                            <ul className='max-h-32 overflow-y-auto'>
                                {phase.result.failed.map((failure) => (
                                    <li key={`${failure.accession}.${failure.version}`}>
                                        {failure.accession}.{failure.version}: {failure.message}
                                    </li>
                                ))}
                            </ul>
                        </div>
                    )}
                    <div className='flex justify-end'>
                        <Button className='border rounded-md px-3 py-1 bg-primary-600 text-white' onClick={onClose}>
                            Close
                        </Button>
                    </div>
                </div>
            )}
        </BaseDialog>
    );
};

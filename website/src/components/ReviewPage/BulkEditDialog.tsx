import { Zodios } from '@zodios/core';
import axios from 'axios';
import { type FC, useMemo, useState } from 'react';

import { type BulkEditResult, parseSubmittedMetadataNdjson, runBulkEdit } from './bulkEdit.ts';
import type { IssueGroup } from './groupProcessingIssues.ts';
import { backendApi } from '../../services/backendApi.ts';
import { type AccessionVersion, processedStatus } from '../../types/backend.ts';
import type { InputField } from '../../types/config.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { createAuthorizationHeader } from '../../utils/createAuthorizationHeader.ts';
import { BulkEditForm, BulkEditPreview } from '../BulkEdit/BulkEditForm.tsx';
import {
    type BulkEditChange,
    type BulkEditOperation,
    planBulkEdit,
    prefillFromIssueGroup,
    summarizeChanges,
} from '../BulkEdit/bulkEditOperation.ts';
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
    | { name: 'preview'; changes: BulkEditChange<AccessionVersion>[]; operation: BulkEditOperation }
    | { name: 'running'; done: number; total: number }
    | { name: 'finished'; result: BulkEditResult };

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
    const prefill = useMemo(
        () =>
            prefillFromIssueGroup(
                issueGroup,
                editableFields.map((field) => field.name),
            ),
        [issueGroup, editableFields],
    );
    const [phase, setPhase] = useState<Phase>({ name: 'form' });
    const [loadError, setLoadError] = useState<string | undefined>(undefined);

    const headers = createAuthorizationHeader(accessToken);

    const preview = async (operation: BulkEditOperation, onlyIssueGroup: boolean) => {
        const field = operation.field;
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

    const apply = async (changes: BulkEditChange<AccessionVersion>[], plannedOperation: BulkEditOperation) => {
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

    return (
        <BaseDialog title='Edit many sequences at once' isOpen={true} onClose={onClose} className='max-w-2xl'>
            {/* Hidden rather than unmounted during the preview, so that Back keeps what was typed */}
            <div hidden={phase.name !== 'form'}>
                <BulkEditForm
                    fields={editableFields}
                    prefill={prefill}
                    issue={
                        issueGroup === undefined
                            ? undefined
                            : { count: issueGroup.entries.length, message: issueGroup.exampleMessage }
                    }
                    entryNoun='sequence'
                    allEntriesLabel='all processed sequences of the group'
                    error={loadError === undefined ? undefined : `Could not load values: ${loadError}`}
                    onCancel={onClose}
                    onPreview={(operation, onlyIssueGroup) => void preview(operation, onlyIssueGroup)}
                />
            </div>
            {phase.name === 'preview' && (
                <BulkEditPreview
                    changes={phase.changes}
                    summary={summarizeChanges(phase.changes)}
                    entryNoun='sequence'
                    fieldLabel={
                        editableFields.find((f) => f.name === phase.operation.field)?.displayName ??
                        phase.operation.field
                    }
                    note='Each edited sequence is processed again; its errors and warnings update when that is done.'
                    footer={
                        unprocessedCount > 0 && (
                            <div className='text-yellow-700'>
                                {unprocessedCount} sequence{unprocessedCount === 1 ? ' is' : 's are'} still being
                                processed and not included. Run the edit again once processing is done.
                            </div>
                        )
                    }
                    onBack={() => setPhase({ name: 'form' })}
                    onApply={() => void apply(phase.changes, phase.operation)}
                />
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

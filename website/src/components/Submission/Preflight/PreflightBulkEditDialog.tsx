import { type FC, useMemo, useState } from 'react';

import { applyMetadataEdit, type MetadataTable, planMetadataEdit } from './editMetadata.ts';
import type { PreflightEntry, PreflightField } from './preflight.ts';
import { BulkEditForm, BulkEditPreview } from '../../BulkEdit/BulkEditForm.tsx';
import { type BulkEditOperation, prefillFromIssueGroup, summarizeChanges } from '../../BulkEdit/bulkEditOperation.ts';
import type { IssueGroup } from '../../ReviewPage/groupProcessingIssues.ts';
import { BaseDialog } from '../../common/BaseDialog.tsx';

type PreflightBulkEditDialogProps = {
    group: IssueGroup<PreflightEntry>;
    fields: PreflightField[];
    table: MetadataTable;
    onApply: (table: MetadataTable, description: string) => void;
    onClose: () => void;
};

type Planned = { operation: BulkEditOperation; onlyRows: Set<number> | undefined };

/** The review page's bulk edit, applied to the picked metadata file in memory instead of to submitted entries. */
export const PreflightBulkEditDialog: FC<PreflightBulkEditDialogProps> = ({
    group,
    fields,
    table,
    onApply,
    onClose,
}) => {
    const prefill = useMemo(
        () =>
            prefillFromIssueGroup(
                group,
                fields.map((field) => field.name),
            ),
        [group, fields],
    );
    const issueRows = useMemo(
        () => new Set(group.entries.filter((entry) => entry.kind === 'row').map((entry) => entry.row)),
        [group],
    );
    const [planned, setPlanned] = useState<Planned | undefined>(undefined);
    const changes = useMemo(
        () => (planned === undefined ? [] : planMetadataEdit(table, planned.operation, planned.onlyRows)),
        [table, planned],
    );
    const fieldLabel = (name: string) => fields.find((field) => field.name === name)?.displayName ?? name;

    return (
        <BaseDialog title='Fix many rows at once' isOpen={true} onClose={onClose} className='max-w-2xl'>
            {/* Hidden rather than unmounted during the preview, so that Back keeps what was typed */}
            <div hidden={planned !== undefined}>
                <BulkEditForm
                    fields={fields}
                    prefill={prefill}
                    issue={issueRows.size > 0 ? { count: issueRows.size, message: group.exampleMessage } : undefined}
                    entryNoun='row'
                    allEntriesLabel='all rows of the file'
                    onCancel={onClose}
                    onPreview={(operation, onlyIssueEntries) =>
                        setPlanned({ operation, onlyRows: onlyIssueEntries ? issueRows : undefined })
                    }
                />
            </div>
            {planned !== undefined && (
                <BulkEditPreview
                    changes={changes}
                    summary={summarizeChanges(changes)}
                    entryNoun='row'
                    fieldLabel={fieldLabel(planned.operation.field)}
                    note={
                        table.header.includes(planned.operation.field)
                            ? 'The edit changes a copy of your file in the browser; the file on your computer stays as it is.'
                            : `The file has no '${planned.operation.field}' column yet; it is added. The file on your computer stays as it is.`
                    }
                    onBack={() => setPlanned(undefined)}
                    onApply={() =>
                        onApply(
                            applyMetadataEdit(table, planned.operation, planned.onlyRows),
                            `${fieldLabel(planned.operation.field)}: ${changes.length} row${changes.length === 1 ? '' : 's'}`,
                        )
                    }
                />
            )}
        </BaseDialog>
    );
};

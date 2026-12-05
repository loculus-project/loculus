import { type FC, type ReactNode, useState } from 'react';

import { type BulkEditOperation, type BulkEditPrefill, type ChangeSummary } from './bulkEditOperation.ts';
import type { InputField } from '../../types/config.ts';
import { Button } from '../common/Button';

const PREVIEW_ROWS = 10;
const SHOWN_SUGGESTIONS = 5;
const SHOWN_OPTIONS = 12;

type BulkEditFormProps = {
    fields: InputField[];
    prefill: BulkEditPrefill;
    /** The issue the edit was opened from, shown above the form; offers to edit only its entries. */
    issue?: { count: number; message: string };
    /** What one entry is called: 'sequence' on the review page, 'row' in the submission preflight. */
    entryNoun: string;
    /** What the edit applies to when not limited to the issue, e.g. 'all rows of the file'. */
    allEntriesLabel: string;
    error?: string;
    onCancel: () => void;
    onPreview: (operation: BulkEditOperation, onlyIssueEntries: boolean) => void;
};

/** The form of the bulk edit dialog: pick a field, then find and replace, set a value or apply the suggestions. */
export const BulkEditForm: FC<BulkEditFormProps> = ({
    fields,
    prefill,
    issue,
    entryNoun,
    allEntriesLabel,
    error,
    onCancel,
    onPreview,
}) => {
    const [field, setField] = useState(prefill.field ?? (fields.length > 0 ? fields[0].name : ''));
    const [kind, setKind] = useState<BulkEditOperation['kind']>(prefill.kind);
    const [find, setFind] = useState(prefill.find);
    const [replaceWith, setReplaceWith] = useState(prefill.replaceWith);
    const [wholeValue, setWholeValue] = useState(true);
    const [caseSensitive, setCaseSensitive] = useState(false);
    const [onlyIssueEntries, setOnlyIssueEntries] = useState(issue !== undefined);

    const suggestions = Object.entries(prefill.suggestions);
    const selectedField = fields.find((f) => f.name === field);
    const operation: BulkEditOperation =
        kind === 'set'
            ? { kind, field, value: replaceWith }
            : kind === 'suggestions'
              ? { kind, field, replacements: prefill.suggestions }
              : { kind, field, find, replaceWith, wholeValue, caseSensitive };

    return (
        <div className='flex flex-col gap-3 text-sm' data-testid='bulk-edit-form'>
            {issue !== undefined && (
                <div className='bg-slate-50 p-2 rounded'>
                    <div className='text-gray-500'>
                        Issue in {issue.count} {plural(entryNoun, issue.count)}:
                    </div>
                    <div>{issue.message}</div>
                </div>
            )}
            <label className='flex flex-col gap-1'>
                <span className='font-semibold'>Field</span>
                <select value={field} onChange={(e) => setField(e.target.value)} className='border rounded p-1'>
                    {fields.map((f) => (
                        <option key={f.name} value={f.name}>
                            {f.displayName ?? f.name}
                        </option>
                    ))}
                </select>
            </label>
            {selectedField?.options !== undefined && (
                <div className='text-xs text-gray-500'>
                    Accepted values:{' '}
                    {selectedField.options
                        .slice(0, SHOWN_OPTIONS)
                        .map((option) => option.name)
                        .join(', ')}
                    {selectedField.options.length > SHOWN_OPTIONS &&
                        `, and ${selectedField.options.length - SHOWN_OPTIONS} more (type to search them)`}
                </div>
            )}
            <div className='flex gap-4'>
                {suggestions.length > 0 && (
                    <label>
                        <input
                            type='radio'
                            checked={kind === 'suggestions'}
                            onChange={() => setKind('suggestions')}
                            className='mr-1'
                        />
                        Use the suggestions
                    </label>
                )}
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
                    <input type='radio' checked={kind === 'set'} onChange={() => setKind('set')} className='mr-1' />
                    Set to a value
                </label>
            </div>
            {kind === 'suggestions' && (
                <ul className='text-xs' data-testid='bulk-edit-suggestions'>
                    {suggestions.slice(0, SHOWN_SUGGESTIONS).map(([value, suggestion]) => (
                        <li key={value}>
                            <code>{value}</code> → <code>{suggestion}</code>
                        </li>
                    ))}
                    {suggestions.length > SHOWN_SUGGESTIONS && (
                        <li className='text-gray-500'>and {suggestions.length - SHOWN_SUGGESTIONS} more</li>
                    )}
                </ul>
            )}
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
            {kind !== 'suggestions' && (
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
            )}
            {issue !== undefined && (
                <label>
                    <input
                        type='checkbox'
                        checked={onlyIssueEntries}
                        onChange={() => setOnlyIssueEntries(!onlyIssueEntries)}
                        className='mr-1'
                    />
                    Only the {issue.count} {plural(entryNoun, issue.count)} with this issue (otherwise {allEntriesLabel}
                    )
                </label>
            )}
            {error !== undefined && <div className='text-red-600'>{error}</div>}
            <div className='flex justify-end gap-2'>
                <Button className='border rounded-md px-3 py-1' onClick={onCancel}>
                    Cancel
                </Button>
                <Button
                    className='border rounded-md px-3 py-1 bg-primary-600 text-white disabled:opacity-50'
                    disabled={field === '' || (kind === 'replace' && find === '')}
                    onClick={() => onPreview(operation, onlyIssueEntries)}
                >
                    Preview changes
                </Button>
            </div>
        </div>
    );
};

type BulkEditPreviewProps = {
    changes: { before: string; after: string }[];
    summary: ChangeSummary[];
    entryNoun: string;
    fieldLabel: string;
    /** Shown under the table when something will change, e.g. that edited sequences are processed again. */
    note?: ReactNode;
    /** Shown whether or not something changes, e.g. which entries were left out. */
    footer?: ReactNode;
    onBack: () => void;
    onApply: () => void;
};

/** The second step of the bulk edit dialog: the distinct before -> after pairs, then apply. */
export const BulkEditPreview: FC<BulkEditPreviewProps> = ({
    changes,
    summary,
    entryNoun,
    fieldLabel,
    note,
    footer,
    onBack,
    onApply,
}) => (
    <div className='flex flex-col gap-3 text-sm' data-testid='bulk-edit-preview'>
        {changes.length === 0 ? (
            <div>No {entryNoun} would change. Check the field and the value to find.</div>
        ) : (
            <>
                <div>
                    <span className='font-semibold'>{changes.length}</span> {plural(entryNoun, changes.length)} will
                    change in <b>{fieldLabel}</b>:
                </div>
                <table className='text-left'>
                    <thead>
                        <tr className='text-gray-500'>
                            <th className='pr-4'>Before</th>
                            <th className='pr-4'>After</th>
                            <th className='capitalize'>{plural(entryNoun, 2)}</th>
                        </tr>
                    </thead>
                    <tbody>
                        {summary.slice(0, PREVIEW_ROWS).map(({ before, after, count }) => (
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
                {summary.length > PREVIEW_ROWS && (
                    <div className='text-gray-500'>and {summary.length - PREVIEW_ROWS} more distinct changes</div>
                )}
                {note !== undefined && <div className='text-gray-500'>{note}</div>}
            </>
        )}
        {footer}
        <div className='flex justify-end gap-2'>
            <Button className='border rounded-md px-3 py-1' onClick={onBack}>
                Back
            </Button>
            {changes.length > 0 && (
                <Button className='border rounded-md px-3 py-1 bg-primary-600 text-white' onClick={onApply}>
                    Apply to {changes.length} {plural(entryNoun, changes.length)}
                </Button>
            )}
        </div>
    </div>
);

function plural(noun: string, count: number) {
    return count === 1 ? noun : `${noun}s`;
}

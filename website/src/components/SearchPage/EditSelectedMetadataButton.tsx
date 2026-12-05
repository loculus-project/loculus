import { type FC, useMemo, useState } from 'react';

import { MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES } from './DownloadDialog/DownloadSubmittedDataButton';
import {
    buildPatchTemplateTsv,
    buildPatchTsv,
    type EntryPatch,
    PATCH_CLEAR_VALUE,
    previewFieldEdits,
    previewUploadedPatch,
} from './bulkMetadataPatch';
import { routes } from '../../routes/routes';
import { getSubmittedValues, reviseMetadata } from '../../services/backendClientSideApi';
import type { InputField } from '../../types/config';
import { downloadBlob } from '../../utils/downloadBlob';
import { formatNumberWithDefaultLocale } from '../../utils/formatNumber';
import { BaseDialog } from '../common/BaseDialog';
import { Button } from '../common/Button';

const NOT_PATCHABLE = new Set(['id', 'submissionId', 'accession', 'version', 'fastaIds', 'versionComment']);

type Props = {
    backendUrl: string;
    accessToken: string;
    organism: string;
    groupId: number;
    inputFields: InputField[];
    selectedAccessionVersions: string[];
    onRevised: () => void;
};

type Mode = 'fields' | 'upload';

type FieldRow = { key: number; field: string; value: string; clear: boolean };

type Preview = { entries: EntryPatch[]; emptiedCells: number };

type Phase =
    | { kind: 'editing' }
    | { kind: 'loading' }
    | { kind: 'preview'; preview: Preview }
    | { kind: 'submitting'; preview: Preview }
    | { kind: 'done'; count: number };

const DIALOG_TITLE = 'Edit metadata of the selected sequences';

export const EditSelectedMetadataButton: FC<Props> = (props) => {
    const [isOpen, setIsOpen] = useState(false);
    const count = props.selectedAccessionVersions.length;
    const tooMany = count > MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES;

    return (
        <>
            <Button
                variant='outline'
                className='ml-2'
                disabled={tooMany}
                title={
                    tooMany
                        ? `Select at most ${formatNumberWithDefaultLocale(MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES)} sequences`
                        : undefined
                }
                onClick={() => setIsOpen(true)}
            >
                Edit metadata of selected ({formatNumberWithDefaultLocale(count)})
            </Button>
            {isOpen && <EditSelectedMetadataDialog {...props} onClose={() => setIsOpen(false)} />}
        </>
    );
};

const EditSelectedMetadataDialog: FC<Props & { onClose: () => void }> = ({
    backendUrl,
    accessToken,
    organism,
    groupId,
    inputFields,
    selectedAccessionVersions,
    onRevised,
    onClose,
}) => {
    const fields = useMemo(
        () => inputFields.filter((field) => field.noEdit !== true && !NOT_PATCHABLE.has(field.name)),
        [inputFields],
    );
    const fieldNames = useMemo(() => fields.map((field) => field.name), [fields]);
    const [mode, setMode] = useState<Mode>('fields');
    const [rows, setRows] = useState<FieldRow[]>([{ key: 0, field: fields[0]?.name ?? '', value: '', clear: false }]);
    const [nextKey, setNextKey] = useState(1);
    const [file, setFile] = useState<File | null>(null);
    const [versionComment, setVersionComment] = useState('');
    const [phase, setPhase] = useState<Phase>({ kind: 'editing' });
    const [errors, setErrors] = useState<string[]>([]);
    const [templateLoading, setTemplateLoading] = useState(false);
    const [templateFields, setTemplateFields] = useState<Set<string>>(new Set());

    const editable = phase.kind === 'editing';
    const usedFields = new Set(rows.map((row) => row.field));
    const rowsComplete = rows.every((row) => row.field !== '' && (row.clear || row.value !== ''));
    const canPreview = mode === 'fields' ? rowsComplete : file !== null;

    const updateRow = (key: number, change: Partial<FieldRow>) =>
        setRows((current) => current.map((row) => (row.key === key ? { ...row, ...change } : row)));

    const addRow = () => {
        const field = fields.find((it) => !usedFields.has(it.name))?.name ?? '';
        setRows((current) => [...current, { key: nextKey, field, value: '', clear: false }]);
        setNextKey(nextKey + 1);
    };

    const loadCurrent = async (wanted: string[] | undefined) => {
        const result = await getSubmittedValues(backendUrl, organism, accessToken, wanted, selectedAccessionVersions);
        if (!result.ok) {
            setErrors([`Could not load the current values: ${result.error.detail}`]);
            return undefined;
        }
        return result.value;
    };

    const downloadTemplate = async () => {
        setErrors([]);
        setTemplateLoading(true);
        const columns = fieldNames.filter((name) => templateFields.has(name));
        const current = await loadCurrent(columns);
        setTemplateLoading(false);
        if (current !== undefined) {
            const tsv = buildPatchTemplateTsv(current, columns);
            downloadBlob(new Blob([tsv], { type: 'text/tab-separated-values' }), `${organism}_metadata_patch.tsv`);
        }
    };

    const loadPreview = async () => {
        setErrors([]);
        setPhase({ kind: 'loading' });
        if (mode === 'fields') {
            const current = await loadCurrent(rows.map((row) => row.field));
            if (current === undefined) {
                setPhase({ kind: 'editing' });
                return;
            }
            const edits = rows.map((row) => ({ field: row.field, value: row.clear ? '' : row.value }));
            setPhase({ kind: 'preview', preview: { entries: previewFieldEdits(current, edits), emptiedCells: 0 } });
            return;
        }
        if (file === null) {
            setPhase({ kind: 'editing' });
            return;
        }
        const [text, current] = await Promise.all([file.text(), loadCurrent(undefined)]);
        if (current === undefined) {
            setPhase({ kind: 'editing' });
            return;
        }
        const result = previewUploadedPatch(text, current, fieldNames);
        if (!result.ok) {
            setErrors(result.errors);
            setPhase({ kind: 'editing' });
            return;
        }
        setPhase({ kind: 'preview', preview: result.value });
    };

    const submit = async (preview: Preview) => {
        setErrors([]);
        setPhase({ kind: 'submitting', preview });
        const result = await reviseMetadata(
            backendUrl,
            organism,
            accessToken,
            buildPatchTsv(preview.entries, versionComment.trim()),
        );
        if (!result.ok) {
            setErrors([`The revision failed, nothing was changed: ${result.error.detail}`]);
            setPhase({ kind: 'preview', preview });
            return;
        }
        setPhase({ kind: 'done', count: result.value.length });
    };

    if (phase.kind === 'done') {
        // Clearing the selection unmounts this dialog, so it waits until the user has seen the result.
        const closeAfterRevision = () => {
            onClose();
            onRevised();
        };
        return (
            <BaseDialog title={DIALOG_TITLE} isOpen={true} onClose={closeAfterRevision}>
                <div className='space-y-4'>
                    <p>
                        Created {formatNumberWithDefaultLocale(phase.count)} revised versions. They are processed like
                        any revision and then wait for approval on the review page.
                    </p>
                    <div className='flex justify-end gap-2'>
                        <Button variant='outline' onClick={closeAfterRevision}>
                            Close
                        </Button>
                        <Button as='a' variant='primary' href={routes.userSequenceReviewPage(organism, groupId)}>
                            Go to review page
                        </Button>
                    </div>
                </div>
            </BaseDialog>
        );
    }

    const changedCount =
        phase.kind === 'preview' || phase.kind === 'submitting'
            ? phase.preview.entries.filter((entry) => entry.changes.length > 0).length
            : 0;

    return (
        <BaseDialog title={DIALOG_TITLE} isOpen={true} onClose={onClose}>
            <div className='space-y-4'>
                <p className='text-sm text-gray-700'>
                    Creates a new version of each of the{' '}
                    {formatNumberWithDefaultLocale(selectedAccessionVersions.length)} selected sequences that changes.
                    Only the edited fields change; sequences, files and all other metadata are copied from the selected
                    version.
                </p>

                <div className='flex gap-4 border-b' role='tablist'>
                    {(
                        [
                            ['fields', 'Same values for all'],
                            ['upload', 'Upload a patch file'],
                        ] as const
                    ).map(([value, label]) => (
                        <Button
                            key={value}
                            role='tab'
                            aria-selected={mode === value}
                            disabled={!editable}
                            className={`pb-1 -mb-px border-b-2 ${mode === value ? 'border-primary-600 font-semibold' : 'border-transparent text-gray-600'}`}
                            onClick={() => {
                                if (value === 'upload' && templateFields.size === 0) {
                                    // Carry over the fields already picked on the first tab.
                                    setTemplateFields(
                                        new Set(
                                            rows.filter((row) => row.clear || row.value !== '').map((row) => row.field),
                                        ),
                                    );
                                }
                                setMode(value);
                                setErrors([]);
                            }}
                        >
                            {label}
                        </Button>
                    ))}
                </div>

                {mode === 'fields' ? (
                    <div className='space-y-2'>
                        <p className='text-sm text-gray-600'>
                            Each field gets the same value on every selected sequence.
                        </p>
                        {rows.map((row, index) => {
                            const options = fields.find((it) => it.name === row.field)?.options;
                            const listId = `patch-value-options-${row.key}`;
                            return (
                                <div key={row.key} className='flex items-center gap-2' data-testid='patch-field-row'>
                                    <select
                                        aria-label={`Field ${index + 1}`}
                                        className='border rounded px-2 py-1 w-56'
                                        value={row.field}
                                        disabled={!editable}
                                        onChange={(e) => updateRow(row.key, { field: e.target.value, value: '' })}
                                    >
                                        {fields
                                            .filter((it) => it.name === row.field || !usedFields.has(it.name))
                                            .map((it) => (
                                                <option key={it.name} value={it.name}>
                                                    {it.displayName ?? it.name}
                                                </option>
                                            ))}
                                    </select>
                                    <input
                                        aria-label={`New value ${index + 1}`}
                                        className='border rounded px-2 py-1 flex-1'
                                        placeholder={row.clear ? '(empty)' : 'New value'}
                                        list={options !== undefined ? listId : undefined}
                                        value={row.clear ? '' : row.value}
                                        disabled={row.clear || !editable}
                                        onChange={(e) => updateRow(row.key, { value: e.target.value })}
                                    />
                                    {options !== undefined && (
                                        <datalist id={listId}>
                                            {options.map((option) => (
                                                <option key={option.name} value={option.name} />
                                            ))}
                                        </datalist>
                                    )}
                                    <label className='flex items-center gap-1 text-sm whitespace-nowrap'>
                                        <input
                                            type='checkbox'
                                            checked={row.clear}
                                            disabled={!editable}
                                            onChange={(e) => updateRow(row.key, { clear: e.target.checked })}
                                        />
                                        Clear
                                    </label>
                                    <Button
                                        className='text-gray-500 hover:text-red-600 px-1 disabled:opacity-30'
                                        aria-label={`Remove field ${index + 1}`}
                                        title='Remove this field'
                                        disabled={!editable || rows.length === 1}
                                        onClick={() => setRows((current) => current.filter((it) => it.key !== row.key))}
                                    >
                                        ×
                                    </Button>
                                </div>
                            );
                        })}
                        <Button
                            variant='outline'
                            className='text-sm'
                            disabled={!editable || usedFields.size >= fields.length}
                            onClick={addRow}
                        >
                            + Add field
                        </Button>
                    </div>
                ) : (
                    <div className='space-y-2 text-sm'>
                        <p className='text-gray-600'>
                            For different values per sequence: pick the columns, download the template, which holds the
                            current values of the selected sequences, change the cells you want to revise, and upload
                            it. Cells that keep their current value change nothing, and columns you delete stay as they
                            are. An empty cell also leaves the field unchanged; write <code>{PATCH_CLEAR_VALUE}</code>{' '}
                            to empty it.
                        </p>
                        <TemplateColumnPicker
                            fields={fields}
                            selected={templateFields}
                            disabled={!editable}
                            onChange={setTemplateFields}
                        />
                        <div className='flex items-center gap-4'>
                            <Button
                                variant='outline'
                                disabled={!editable || templateLoading || templateFields.size === 0}
                                onClick={() => void downloadTemplate()}
                            >
                                {templateLoading
                                    ? 'Preparing…'
                                    : `Download template (${formatNumberWithDefaultLocale(templateFields.size)} columns)`}
                            </Button>
                            <input
                                type='file'
                                aria-label='Patch file'
                                accept='.tsv,.txt,text/tab-separated-values'
                                disabled={!editable}
                                onChange={(e) => setFile(e.target.files?.[0] ?? null)}
                            />
                        </div>
                    </div>
                )}

                <div className='grid grid-cols-[10rem_1fr] gap-2 items-center'>
                    <label htmlFor='patch-comment'>Version comment</label>
                    <input
                        id='patch-comment'
                        className='border rounded px-2 py-1'
                        placeholder='Optional: why these sequences are revised'
                        value={versionComment}
                        disabled={!editable}
                        onChange={(e) => setVersionComment(e.target.value)}
                    />
                </div>

                {(phase.kind === 'preview' || phase.kind === 'submitting') && <PreviewTable preview={phase.preview} />}

                {errors.length > 0 && (
                    <ul className='text-red-600 text-sm list-disc pl-5' data-testid='patch-errors'>
                        {errors.map((error) => (
                            <li key={error}>{error}</li>
                        ))}
                    </ul>
                )}

                <div className='flex justify-end gap-2'>
                    {phase.kind === 'editing' || phase.kind === 'loading' ? (
                        <>
                            <Button variant='outline' onClick={onClose}>
                                Cancel
                            </Button>
                            <Button
                                variant='primary'
                                disabled={phase.kind === 'loading' || !canPreview}
                                onClick={() => void loadPreview()}
                            >
                                {phase.kind === 'loading' ? 'Loading…' : 'Preview changes'}
                            </Button>
                        </>
                    ) : (
                        <>
                            <Button
                                variant='outline'
                                disabled={phase.kind === 'submitting'}
                                onClick={() => setPhase({ kind: 'editing' })}
                            >
                                Back
                            </Button>
                            <Button
                                variant='primary'
                                disabled={phase.kind === 'submitting' || changedCount === 0}
                                onClick={() => void submit(phase.preview)}
                            >
                                {phase.kind === 'submitting'
                                    ? 'Revising…'
                                    : `Revise ${formatNumberWithDefaultLocale(changedCount)} sequences`}
                            </Button>
                        </>
                    )}
                </div>
            </div>
        </BaseDialog>
    );
};

const TemplateColumnPicker: FC<{
    fields: InputField[];
    selected: Set<string>;
    disabled: boolean;
    onChange: (selected: Set<string>) => void;
}> = ({ fields, selected, disabled, onChange }) => {
    const [filter, setFilter] = useState('');
    const needle = filter.trim().toLowerCase();
    const shown = fields.filter(
        (field) =>
            needle === '' ||
            field.name.toLowerCase().includes(needle) ||
            (field.displayName ?? '').toLowerCase().includes(needle),
    );
    const toggle = (name: string, checked: boolean) => {
        const next = new Set(selected);
        if (checked) {
            next.add(name);
        } else {
            next.delete(name);
        }
        onChange(next);
    };
    return (
        <div className='border rounded p-2 space-y-1'>
            <div className='flex items-center gap-2'>
                <span className='font-medium'>Template columns</span>
                <input
                    aria-label='Filter template columns'
                    className='border rounded px-2 py-0.5 flex-1'
                    placeholder='Filter fields'
                    value={filter}
                    disabled={disabled}
                    onChange={(e) => setFilter(e.target.value)}
                />
                <Button
                    className='text-primary-700 hover:underline disabled:opacity-50'
                    disabled={disabled}
                    onClick={() => onChange(new Set([...selected, ...shown.map((field) => field.name)]))}
                >
                    {needle === '' ? 'All' : 'All shown'}
                </Button>
                <Button
                    className='text-primary-700 hover:underline disabled:opacity-50'
                    disabled={disabled}
                    onClick={() => onChange(new Set())}
                >
                    None
                </Button>
            </div>
            <div className='max-h-32 overflow-y-auto grid grid-cols-2 md:grid-cols-3 gap-x-4'>
                {shown.map((field) => (
                    <label key={field.name} className='flex items-center gap-1 truncate' title={field.name}>
                        <input
                            type='checkbox'
                            checked={selected.has(field.name)}
                            disabled={disabled}
                            onChange={(e) => toggle(field.name, e.target.checked)}
                        />
                        {field.displayName ?? field.name}
                    </label>
                ))}
            </div>
        </div>
    );
};

const PREVIEW_ROW_LIMIT = 200;

const PreviewTable: FC<{ preview: Preview }> = ({ preview }) => {
    const { entries, emptiedCells } = preview;
    const changed = entries.filter((entry) => entry.changes.length > 0);
    const unchanged = entries.filter((entry) => entry.changes.length === 0);
    const valueCount = changed.reduce((sum, entry) => sum + entry.changes.length, 0);
    const shown = [...changed, ...unchanged].slice(0, PREVIEW_ROW_LIMIT);
    return (
        <div>
            <p className='text-sm mb-1'>
                {formatNumberWithDefaultLocale(changed.length)} sequences change (
                {formatNumberWithDefaultLocale(valueCount)} values)
                {unchanged.length > 0 &&
                    `; ${formatNumberWithDefaultLocale(unchanged.length)} stay as they are and are skipped`}
                .
            </p>
            {emptiedCells > 0 && (
                <p className='text-sm text-amber-700 mb-1'>
                    {formatNumberWithDefaultLocale(emptiedCells)} empty cells in the file leave a current value
                    unchanged. Write <code>{PATCH_CLEAR_VALUE}</code> to empty a field.
                </p>
            )}
            <div className='max-h-80 overflow-y-auto border rounded'>
                <table className='w-full text-sm'>
                    <thead className='bg-gray-50 sticky top-0'>
                        <tr>
                            <th className='text-left px-2 py-1'>Sequence</th>
                            <th className='text-left px-2 py-1'>Field</th>
                            <th className='text-left px-2 py-1'>Current</th>
                            <th className='text-left px-2 py-1'>New</th>
                        </tr>
                    </thead>
                    <tbody>
                        {shown.flatMap((entry) => {
                            const id = `${entry.accession}.${entry.version}`;
                            if (entry.changes.length === 0) {
                                return [
                                    <tr key={id} className='text-gray-400 border-t' data-testid='patch-preview-row'>
                                        <td className='px-2 py-1'>{id}</td>
                                        <td className='px-2 py-1' colSpan={3}>
                                            unchanged
                                        </td>
                                    </tr>,
                                ];
                            }
                            return entry.changes.map((change, index) => (
                                <tr
                                    key={`${id}-${change.field}`}
                                    className={index === 0 ? 'border-t' : ''}
                                    data-testid='patch-preview-row'
                                >
                                    <td className='px-2 py-1 align-top'>{index === 0 ? id : ''}</td>
                                    <td className='px-2 py-1 text-gray-600'>{change.field}</td>
                                    <td className='px-2 py-1 line-through decoration-red-400'>{change.current}</td>
                                    <td className='px-2 py-1'>{change.next === '' ? '(empty)' : change.next}</td>
                                </tr>
                            ));
                        })}
                    </tbody>
                </table>
                {entries.length > PREVIEW_ROW_LIMIT && (
                    <p className='text-xs text-gray-500 p-2'>
                        Showing the first {PREVIEW_ROW_LIMIT} of {formatNumberWithDefaultLocale(entries.length)}{' '}
                        sequences.
                    </p>
                )}
            </div>
        </div>
    );
};

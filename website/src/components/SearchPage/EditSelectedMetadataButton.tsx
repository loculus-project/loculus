import { type FC, useMemo, useState } from 'react';

import { MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES } from './DownloadDialog/DownloadSubmittedDataButton';
import { buildPatchTsv, type PatchPreviewRow, previewPatch } from './bulkMetadataPatch';
import { routes } from '../../routes/routes';
import { getSubmittedFieldValues, reviseMetadata } from '../../services/backendClientSideApi';
import type { InputField } from '../../types/config';
import { formatNumberWithDefaultLocale } from '../../utils/formatNumber';
import { BaseDialog } from '../common/BaseDialog';
import { Button } from '../common/Button';

const NOT_PATCHABLE = new Set(['id', 'submissionId', 'accession', 'fastaIds', 'versionComment']);

type Props = {
    backendUrl: string;
    accessToken: string;
    organism: string;
    groupId: number;
    inputFields: InputField[];
    selectedAccessionVersions: string[];
    onRevised: () => void;
};

type Phase =
    | { kind: 'editing' }
    | { kind: 'loading' }
    | { kind: 'preview'; rows: PatchPreviewRow[] }
    | { kind: 'submitting'; rows: PatchPreviewRow[] }
    | { kind: 'done'; count: number };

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
    const [field, setField] = useState(fields[0]?.name ?? '');
    const [clear, setClear] = useState(false);
    const [newValue, setNewValue] = useState('');
    const [versionComment, setVersionComment] = useState('');
    const [phase, setPhase] = useState<Phase>({ kind: 'editing' });
    const [error, setError] = useState<string | null>(null);

    const effectiveValue = clear ? '' : newValue;
    const options = fields.find((it) => it.name === field)?.options;

    const loadPreview = async () => {
        setError(null);
        setPhase({ kind: 'loading' });
        const result = await getSubmittedFieldValues(
            backendUrl,
            organism,
            accessToken,
            field,
            selectedAccessionVersions,
        );
        if (!result.ok) {
            setError(`Could not load the current values: ${result.error.detail}`);
            setPhase({ kind: 'editing' });
            return;
        }
        setPhase({ kind: 'preview', rows: previewPatch(result.value, effectiveValue) });
    };

    const submit = async (rows: PatchPreviewRow[]) => {
        setError(null);
        setPhase({ kind: 'submitting', rows });
        const result = await reviseMetadata(
            backendUrl,
            organism,
            accessToken,
            buildPatchTsv(field, rows, versionComment.trim()),
        );
        if (!result.ok) {
            setError(`The revision failed, nothing was changed: ${result.error.detail}`);
            setPhase({ kind: 'preview', rows });
            return;
        }
        setPhase({ kind: 'done', count: result.value.length });
        onRevised();
    };

    return (
        <BaseDialog title='Edit metadata of the selected sequences' isOpen={true} onClose={onClose}>
            {phase.kind === 'done' ? (
                <div className='space-y-4'>
                    <p>
                        Created {formatNumberWithDefaultLocale(phase.count)} revised versions. They are processed like
                        any revision and then wait for approval on the review page.
                    </p>
                    <div className='flex justify-end gap-2'>
                        <Button variant='outline' onClick={onClose}>
                            Close
                        </Button>
                        <Button as='a' variant='primary' href={routes.userSequenceReviewPage(organism, groupId)}>
                            Go to review page
                        </Button>
                    </div>
                </div>
            ) : (
                <div className='space-y-4'>
                    <p className='text-sm text-gray-700'>
                        Creates one new version of each of the{' '}
                        {formatNumberWithDefaultLocale(selectedAccessionVersions.length)} selected sequences. Only the
                        chosen field changes; sequences, files and all other metadata are copied from the selected
                        version.
                    </p>
                    <div className='grid grid-cols-[10rem_1fr] gap-2 items-center'>
                        <label htmlFor='patch-field'>Field</label>
                        <select
                            id='patch-field'
                            className='border rounded px-2 py-1'
                            value={field}
                            disabled={phase.kind !== 'editing'}
                            onChange={(e) => {
                                setField(e.target.value);
                                setNewValue('');
                            }}
                        >
                            {fields.map((it) => (
                                <option key={it.name} value={it.name}>
                                    {it.displayName ?? it.name}
                                </option>
                            ))}
                        </select>
                        <label htmlFor='patch-value'>New value</label>
                        <div className='flex items-center gap-4'>
                            <input
                                id='patch-value'
                                className='border rounded px-2 py-1 flex-1'
                                list={options !== undefined ? 'patch-value-options' : undefined}
                                value={newValue}
                                disabled={clear || phase.kind !== 'editing'}
                                onChange={(e) => setNewValue(e.target.value)}
                            />
                            {options !== undefined && (
                                <datalist id='patch-value-options'>
                                    {options.map((option) => (
                                        <option key={option.name} value={option.name} />
                                    ))}
                                </datalist>
                            )}
                            <label className='flex items-center gap-1 text-sm'>
                                <input
                                    type='checkbox'
                                    checked={clear}
                                    disabled={phase.kind !== 'editing'}
                                    onChange={(e) => setClear(e.target.checked)}
                                />
                                Clear the field
                            </label>
                        </div>
                        <label htmlFor='patch-comment'>Version comment</label>
                        <input
                            id='patch-comment'
                            className='border rounded px-2 py-1'
                            placeholder='Optional: why these sequences are revised'
                            value={versionComment}
                            disabled={phase.kind !== 'editing'}
                            onChange={(e) => setVersionComment(e.target.value)}
                        />
                    </div>

                    {(phase.kind === 'preview' || phase.kind === 'submitting') && <PreviewTable rows={phase.rows} />}

                    {error !== null && <p className='text-red-600 text-sm'>{error}</p>}

                    <div className='flex justify-end gap-2'>
                        {phase.kind === 'editing' || phase.kind === 'loading' ? (
                            <>
                                <Button variant='outline' onClick={onClose}>
                                    Cancel
                                </Button>
                                <Button
                                    variant='primary'
                                    disabled={phase.kind === 'loading' || field === '' || (!clear && newValue === '')}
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
                                    disabled={phase.kind === 'submitting' || !phase.rows.some((row) => row.changes)}
                                    onClick={() => void submit(phase.rows)}
                                >
                                    {phase.kind === 'submitting'
                                        ? 'Revising…'
                                        : `Revise ${formatNumberWithDefaultLocale(phase.rows.filter((row) => row.changes).length)} sequences`}
                                </Button>
                            </>
                        )}
                    </div>
                </div>
            )}
        </BaseDialog>
    );
};

const PREVIEW_ROW_LIMIT = 200;

const PreviewTable: FC<{ rows: PatchPreviewRow[] }> = ({ rows }) => {
    const unchanged = rows.filter((row) => !row.changes).length;
    return (
        <div>
            <p className='text-sm mb-1'>
                {formatNumberWithDefaultLocale(rows.length - unchanged)} sequences change
                {unchanged > 0 &&
                    `, ${formatNumberWithDefaultLocale(unchanged)} already have this value and are skipped`}
                .
            </p>
            <div className='max-h-80 overflow-y-auto border rounded'>
                <table className='w-full text-sm'>
                    <thead className='bg-gray-50 sticky top-0'>
                        <tr>
                            <th className='text-left px-2 py-1'>Sequence</th>
                            <th className='text-left px-2 py-1'>Current</th>
                            <th className='text-left px-2 py-1'>New</th>
                        </tr>
                    </thead>
                    <tbody>
                        {rows.slice(0, PREVIEW_ROW_LIMIT).map((row) => (
                            <tr
                                key={`${row.accession}.${row.version}`}
                                className={row.changes ? '' : 'text-gray-400'}
                                data-testid='patch-preview-row'
                            >
                                <td className='px-2 py-1'>
                                    {row.accession}.{row.version}
                                </td>
                                <td className='px-2 py-1 line-through decoration-red-400'>
                                    {row.changes ? (row.value ?? '') : ''}
                                </td>
                                <td className='px-2 py-1'>{row.changes ? row.newValue || '(empty)' : 'unchanged'}</td>
                            </tr>
                        ))}
                    </tbody>
                </table>
                {rows.length > PREVIEW_ROW_LIMIT && (
                    <p className='text-xs text-gray-500 p-2'>
                        Showing the first {PREVIEW_ROW_LIMIT} of {formatNumberWithDefaultLocale(rows.length)}.
                    </p>
                )}
            </div>
        </div>
    );
};

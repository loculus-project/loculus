import { useMutation } from '@tanstack/react-query';
import { type FC, useState } from 'react';
import { toast } from 'react-toastify';

import { getErrorMessage } from '../../services/apiRequest';
import { submitToEna } from '../../services/enaDepositionApi';
import { type EnaSubmissionCandidates, enaSubmissionCandidates } from '../../types/backend';
import { BaseDialog } from '../common/BaseDialog';
import { Button } from '../common/Button';
import ErrorBox from '../common/ErrorBox';

interface Props {
    organism: string;
    page: number;
    entries: EnaSubmissionCandidates['entries'];
    onSubmitted: () => void;
    onClose: () => void;
}

/** Shows the JSON that is sent to the ena-deposition pod. It stays open on errors, so that no edits are lost. */
export const EnaSubmissionDialog: FC<Props> = ({ organism, page, entries, onSubmitted, onClose }) => {
    const [json, setJson] = useState(() => JSON.stringify(entries, null, 2));

    const submit = useMutation({
        mutationFn: async () => {
            const editedEntries = parseEntries(json);
            const { inserted } = await submitToEna({ organism, page, entries: editedEntries });
            return { inserted: inserted.length, total: Object.keys(editedEntries).length };
        },
        onSuccess: ({ inserted, total }) => {
            const message = `Added ${inserted} of ${total} sequences to the ENA submission queue.`;
            if (inserted === total) {
                toast.success(`${message} They disappear from this list shortly.`, {
                    position: 'top-center',
                    autoClose: 3000,
                });
            } else {
                toast.warn(`${message} The others are suppressed or already in the queue.`, {
                    position: 'top-center',
                    autoClose: false,
                });
            }
            onSubmitted();
        },
    });

    return (
        <BaseDialog title='Submit to ENA' isOpen onClose={onClose} className='max-w-5xl'>
            <p className='mb-4'>
                This JSON is sent to the ENA deposition pipeline. Changes only affect the submission to ENA, the
                sequences in this database stay the same.
            </p>
            <textarea
                aria-label='Entries to submit'
                className='w-full h-[60vh] font-mono text-xs'
                spellCheck={false}
                value={json}
                onChange={(event) => setJson(event.target.value)}
            />
            {submit.error !== null && <ErrorBox>Failed to submit to ENA: {getErrorMessage(submit.error)}</ErrorBox>}
            <div className='flex justify-end gap-4 mt-4'>
                <Button variant='outline' onClick={onClose}>
                    Cancel
                </Button>
                <Button variant='primary' disabled={submit.isPending} onClick={() => submit.mutate()}>
                    Submit
                </Button>
            </div>
        </BaseDialog>
    );
};

function parseEntries(json: string): EnaSubmissionCandidates['entries'] {
    const result = enaSubmissionCandidates.shape.entries.safeParse(JSON.parse(json));
    if (!result.success) {
        throw new Error(result.error.issues.map(({ path, message }) => `${path.join(' > ')}: ${message}`).join('; '));
    }
    return result.data;
}

import { type FC, type ReactNode, useState } from 'react';
import { confirmAlert } from 'react-confirm-alert';

import { type AuthorFixKind, applyAuthorFix, checkAuthorList } from './authorChecks';
import { type AuthorListOccurrence, parseAuthors } from './authorNames';
import { Button } from '../common/Button';
import { ModalBox } from '../common/ModalBox';

const MAX_DISPLAYED_AUTHOR_LISTS = 100;

const AUTHOR_PROBLEM_LABELS = {
    missingComma: 'missing comma',
    tooManyCommas: 'too many commas',
    missingLastName: 'missing last name',
} as const;

type AuthorNamesTableProps = {
    /** `original` is what is in the file, `authors` what will be submitted after fixes. */
    authorLists: (AuthorListOccurrence & { original: string })[];
    onFix: (original: string, kind: AuthorFixKind) => void;
};

const AuthorNamesTable: FC<AuthorNamesTableProps> = ({ authorLists, onFix }) => {
    const displayedAuthorLists = authorLists.slice(0, MAX_DISPLAYED_AUTHOR_LISTS);
    const numberOfHiddenAuthorLists = authorLists.length - displayedAuthorLists.length;

    return (
        <div className='mt-4 max-h-[45vh] space-y-4 overflow-y-auto pr-1'>
            {displayedAuthorLists.map(({ authors, original, numberOfEntries }, listIndex) => (
                <div key={original}>
                    {authorLists.length > 1 && (
                        <p className='text-xs text-gray-600 mb-1'>
                            Author list {listIndex + 1} (used by {numberOfEntries}{' '}
                            {numberOfEntries === 1 ? 'entry' : 'entries'})
                        </p>
                    )}
                    <table className='w-full table-fixed text-sm border border-gray-200'>
                        <thead className='bg-gray-50 text-left'>
                            <tr>
                                <th className='px-2 py-1 font-medium'>First name</th>
                                <th className='px-2 py-1 font-medium'>Last name</th>
                            </tr>
                        </thead>
                        <tbody>
                            {parseAuthors(authors).map((author, authorIndex) => (
                                <tr key={authorIndex} className='border-t border-gray-200'>
                                    {author.status === 'ok' ? (
                                        <>
                                            <td className='px-2 py-1'>
                                                {author.firstName !== '' ? (
                                                    author.firstName
                                                ) : (
                                                    <span className='italic text-gray-500'>none</span>
                                                )}
                                            </td>
                                            <td className='px-2 py-1'>{author.lastName}</td>
                                        </>
                                    ) : (
                                        <td colSpan={2} className='px-2 py-1 text-red-700'>
                                            {author.raw}
                                            <span className='italic'>
                                                {' '}
                                                ({AUTHOR_PROBLEM_LABELS[author.status]}: this author will be rejected)
                                            </span>
                                        </td>
                                    )}
                                </tr>
                            ))}
                        </tbody>
                    </table>
                    <ul className='mt-1 space-y-1' aria-label='Author list warnings'>
                        {checkAuthorList(authors, authorLists).map((warning) => (
                            <li key={warning.kind + warning.message} className='text-xs text-amber-800'>
                                {warning.message}
                                {warning.fix !== undefined && (
                                    <Button
                                        type='button'
                                        size='xs'
                                        variant='outline'
                                        className='ml-2'
                                        onClick={() => onFix(original, warning.fix!.kind)}
                                    >
                                        {warning.fix.label}
                                        {numberOfEntries > 1 ? ` (${numberOfEntries} entries)` : ''}
                                    </Button>
                                )}
                            </li>
                        ))}
                    </ul>
                </div>
            ))}
            {numberOfHiddenAuthorLists > 0 && (
                <p className='text-xs text-gray-600'>
                    … and {numberOfHiddenAuthorLists} more author {numberOfHiddenAuthorLists === 1 ? 'list' : 'lists'}{' '}
                    not shown.
                </p>
            )}
        </div>
    );
};

export type SubmissionConfirmationStep =
    { type: 'openDataUseTerms' } | { type: 'authorNames'; authorLists: AuthorListOccurrence[] } | { type: 'nextSteps' };

type SubmissionConfirmationWizardProps = {
    steps: SubmissionConfirmationStep[];
    /** `authorEdits` maps author lists as they are in the file to their fixed version. */
    onConfirmation: (authorEdits: Map<string, string>) => void;
    onClose: () => void;
};

/**
 * Walks the user through the confirmations needed before submitting, one step at a time.
 * Confirming the last step calls `onConfirmation`.
 */
export const SubmissionConfirmationWizard: FC<SubmissionConfirmationWizardProps> = ({
    steps,
    onConfirmation,
    onClose,
}) => {
    const [stepIndex, setStepIndex] = useState(0);
    const [authorEdits, setAuthorEdits] = useState<Map<string, string>>(new Map());
    const fixAuthors = (original: string, kind: AuthorFixKind) =>
        setAuthorEdits((prev) => new Map(prev).set(original, applyAuthorFix(kind, prev.get(original) ?? original)));
    const step = steps[stepIndex];
    const isFirstStep = stepIndex === 0;

    const next = () => {
        if (stepIndex === steps.length - 1) {
            onConfirmation(authorEdits);
        } else {
            setStepIndex(stepIndex + 1);
        }
    };

    let content: ReactNode;
    let confirmButtonText: string;
    let closeButtonText: string;
    switch (step.type) {
        case 'openDataUseTerms':
            content = (
                <>
                    <h3 className='font-bold text-lg pr-8'>Open data use terms</h3>
                    <p className='text-sm text-gray-800 mt-2'>
                        You have selected the Open Data Use Terms. Once released under the Open Data Use Terms,
                        sequences will be deposited to INSDC and cannot be changed to the Restricted-Use Data Use Terms.
                    </p>
                </>
            );
            confirmButtonText = 'Continue under Open terms';
            closeButtonText = 'Cancel';
            break;
        case 'authorNames':
            content = (
                <>
                    <h3 className='font-bold text-lg pr-8'>Are first and last names assigned correctly?</h3>
                    <p className='text-sm text-gray-800 mt-2'>
                        In your submission, authors must be given as <i>last name, first name</i>, separated by
                        semicolons (e.g. <code>Smith, Anna; Perez, Tom J.</code>). Please check that the names below
                        have been split correctly. If not, please go back and change your metadata input.
                    </p>
                    <AuthorNamesTable
                        authorLists={step.authorLists.map((l) => ({
                            ...l,
                            original: l.authors,
                            authors: authorEdits.get(l.authors) ?? l.authors,
                        }))}
                        onFix={fixAuthors}
                    />
                </>
            );
            confirmButtonText = 'Names are correct';
            closeButtonText = 'Go back and edit';
            break;
        case 'nextSteps':
            content = (
                <>
                    <h3 className='font-bold text-lg pr-8'>What happens next</h3>
                    <p className='text-sm text-gray-800 mt-2'>
                        When you click <i>Upload</i> your sequences will enter processing. On the next page you will be
                        able to review and <i>release</i> the processed sequences.
                    </p>
                    <p className='text-sm text-gray-800 mt-2'>
                        <strong>The sequences will not be released until you review and release them.</strong>
                    </p>
                </>
            );
            confirmButtonText = 'Upload';
            closeButtonText = 'Cancel';
            break;
    }

    return (
        <ModalBox role='dialog' aria-modal='true' aria-label='Confirm submission'>
            <Button type='button' circle size='sm' variant='ghost' className='absolute right-2 top-2' onClick={onClose}>
                ✕
            </Button>
            {steps.length > 1 && (
                <p className='text-xs font-medium text-gray-600 mb-2'>
                    Step {stepIndex + 1} of {steps.length}
                </p>
            )}
            {content}
            <div className='flex justify-end gap-4 mt-4'>
                <Button
                    type='button'
                    variant='outline'
                    onClick={isFirstStep ? onClose : () => setStepIndex(stepIndex - 1)}
                >
                    {isFirstStep ? closeButtonText : 'Back'}
                </Button>
                <Button type='button' variant='primary' onClick={next}>
                    {confirmButtonText}
                </Button>
            </div>
        </ModalBox>
    );
};

export const displaySubmissionConfirmationWizard = ({
    steps,
    onConfirmation,
}: {
    steps: SubmissionConfirmationStep[];
    onConfirmation: (authorEdits: Map<string, string>) => void;
}) => {
    confirmAlert({
        closeOnClickOutside: false,
        customUI: ({ onClose }) => (
            <SubmissionConfirmationWizard
                steps={steps}
                onConfirmation={(authorEdits) => {
                    onClose();
                    onConfirmation(authorEdits);
                }}
                onClose={onClose}
            />
        ),
    });
};

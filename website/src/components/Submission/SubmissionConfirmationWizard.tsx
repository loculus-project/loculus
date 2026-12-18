import { type FC } from 'react';

import { type AuthorListOccurrence, parseAuthors } from './authorNames';
import { type ConfirmationWizardStep, displayConfirmationWizard } from '../common/ConfirmationWizard';

const MAX_DISPLAYED_AUTHOR_LISTS = 100;

const AUTHOR_PROBLEM_LABELS = {
    missingComma: 'missing comma',
    tooManyCommas: 'too many commas',
    missingLastName: 'missing last name',
} as const;

const AuthorNamesTable: FC<{ authorLists: AuthorListOccurrence[] }> = ({ authorLists }) => {
    const displayedAuthorLists = authorLists.slice(0, MAX_DISPLAYED_AUTHOR_LISTS);
    const numberOfHiddenAuthorLists = authorLists.length - displayedAuthorLists.length;

    return (
        <div className='mt-4 max-h-[45vh] space-y-4 overflow-y-auto pr-1'>
            {displayedAuthorLists.map(({ authors, numberOfEntries }, listIndex) => (
                <div key={authors}>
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

const toWizardStep = (step: SubmissionConfirmationStep): ConfirmationWizardStep => {
    switch (step.type) {
        case 'openDataUseTerms':
            return {
                id: step.type,
                content: (
                    <>
                        <h3 className='font-bold text-lg pr-8'>Open data use terms</h3>
                        <p className='text-sm text-gray-800 mt-2'>
                            You have selected the Open Data Use Terms. Once released under the Open Data Use Terms,
                            sequences will be deposited to INSDC and cannot be changed to the Restricted-Use Data Use
                            Terms.
                        </p>
                    </>
                ),
                confirmButtonText: 'Continue under Open terms',
                closeButtonText: 'Cancel',
            };
        case 'authorNames':
            return {
                id: step.type,
                content: (
                    <>
                        <h3 className='font-bold text-lg pr-8'>Are first and last names assigned correctly?</h3>
                        <p className='text-sm text-gray-800 mt-2'>
                            In your submission, authors must be given as <i>last name, first name</i>, separated by
                            semicolons (e.g. <code>Smith, Anna; Perez, Tom J.</code>). Please check that the names below
                            have been split correctly. If not, please go back and change your metadata input.
                        </p>
                        <AuthorNamesTable authorLists={step.authorLists} />
                    </>
                ),
                confirmButtonText: 'Names are correct',
                closeButtonText: 'Go back and edit',
            };
        case 'nextSteps':
            return {
                id: step.type,
                content: (
                    <>
                        <h3 className='font-bold text-lg pr-8'>What happens next</h3>
                        <p className='text-sm text-gray-800 mt-2'>
                            When you click <i>Upload</i> your sequences will enter processing. On the next page you will
                            be able to review and <i>release</i> the processed sequences.
                        </p>
                        <p className='text-sm text-gray-800 mt-2'>
                            <strong>The sequences will not be released until you review and release them.</strong>
                        </p>
                    </>
                ),
                confirmButtonText: 'Upload',
                closeButtonText: 'Cancel',
            };
    }
};

/**
 * Walks the user through the confirmations needed before submitting, one step at a time.
 * Confirming the last step calls `onConfirmation`.
 */
export const displaySubmissionConfirmationWizard = ({
    steps,
    onConfirmation,
}: {
    steps: SubmissionConfirmationStep[];
    onConfirmation: () => void;
}) => {
    displayConfirmationWizard({ steps: steps.map(toWizardStep), ariaLabel: 'Confirm submission', onConfirmation });
};

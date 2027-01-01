import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ToastContainer } from 'react-toastify';
import { beforeEach, describe, expect, test } from 'vitest';

import { EditPage } from './EditPage.tsx';
import {
    defaultReviewData,
    editableEntry,
    metadataDisplayName,
    metadataKey,
    testAccessToken,
    testOrganism,
} from '../../../vitest.setup.ts';
import {
    approvedForReleaseStatus,
    type ProcessingAnnotation,
    type ProcessingAnnotationSourceType,
    type SequenceEntryToEdit,
    type SubmittedMetadataRecord,
} from '../../types/backend.ts';
import type { InputField } from '../../types/config.ts';
import type { SequenceEntryHistory, SequenceEntryHistoryEntry } from '../../types/lapis.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';

const queryClient = new QueryClient();

const dummyConfig = { backendUrl: 'dummy' } as ClientConfig;
const groupedInputFields = new Map<string, InputField[]>([
    [
        'Header',
        [
            {
                name: metadataKey,
                displayName: metadataDisplayName,
            },
        ],
    ],
]);

const revisionData: SequenceEntryToEdit = { ...defaultReviewData, status: approvedForReleaseStatus };

const baseEntry: SequenceEntryHistoryEntry = {
    submittedAtTimestamp: '',
    accession: defaultReviewData.accession,
    version: 1,
    accessionVersion: `${defaultReviewData.accession}.1`,
    versionStatus: 'LATEST_VERSION',
    isRevocation: false,
};

const revisedHistory: SequenceEntryHistory = [
    { ...baseEntry, versionStatus: 'REVISED' },
    { ...baseEntry, accessionVersion: `${defaultReviewData.accession}.2`, version: 2 },
];

const revokedHistory: SequenceEntryHistory = [
    { ...baseEntry, versionStatus: 'REVOKED' },
    { ...baseEntry, accessionVersion: `${defaultReviewData.accession}.2`, version: 2, isRevocation: true },
];

const REVOKED_WARNING = 'The latest version of this sequence is a revocation.';
const NOT_LATEST_WARNING = 'This is not the latest version of this sequence entry.';

function renderEditPage({
    editedData = defaultReviewData,
    clientConfig = dummyConfig,
    allowSubmissionOfConsensusSequences = true,
    sequenceEntryHistory = undefined as SequenceEntryHistory | undefined,
    inputFields = groupedInputFields,
} = {}) {
    render(
        <QueryClientProvider client={queryClient}>
            <EditPage
                organism={testOrganism}
                dataToEdit={editedData}
                clientConfig={clientConfig}
                accessToken={testAccessToken}
                groupedInputFields={inputFields}
                submissionDataTypes={{
                    consensusSequences: allowSubmissionOfConsensusSequences,
                    maxSequencesPerEntry: 1,
                }}
                sequenceEntryHistory={sequenceEntryHistory}
                fileSharingConfig={{ disableStrictFilenameValidation: false }}
            />
            <ToastContainer />
        </QueryClientProvider>,
    );
}

describe('EditPage', () => {
    beforeEach(() => {
        Object.defineProperty(window, 'location', {
            value: {
                href: '',
            },
        });
    });

    test('should render the form with submit button', async () => {
        renderEditPage();

        const submitButton = screen.getByRole('button', { name: 'Submit edits and proceed to Approval' });
        expect(submitButton).toBeInTheDocument();

        await userEvent.click(submitButton);
    });

    test('should render without allowed submission of consensus sequences', () => {
        renderEditPage({ allowSubmissionOfConsensusSequences: false });

        expect(screen.getByText(/Original data/i)).toBeInTheDocument();
        expectTextInSequenceData.unprocessedMetadata(defaultReviewData.submittedData.metadata);
    });

    test('should show original data', () => {
        renderEditPage();

        expect(screen.getByText(/Original data/i)).toBeInTheDocument();
        expectTextInSequenceData.unprocessedMetadata(defaultReviewData.submittedData.metadata);
    });

    test('should show error and warning tooltips', () => {
        renderEditPage();

        expect(document.querySelector('[data-tooltip-content="errorMessage"]')).toBeTruthy();
        expect(document.querySelector('[data-tooltip-content="warningMessage"]')).toBeTruthy();
    });

    test('should edit, show errors and undo input', async () => {
        renderEditPage();

        await userEvent.click(screen.getByDisplayValue(editableEntry));

        expect(screen.getByText(/errorMessage/i)).toBeInTheDocument();
        expect(screen.getByText(/warningMessage/i)).toBeInTheDocument();

        const someTextToAdd = '_addedText';
        await userEvent.type(screen.getByDisplayValue(editableEntry), someTextToAdd);

        expectTextInSequenceData.unprocessedMetadata({
            [metadataKey]: editableEntry + someTextToAdd,
        });
        const undoButton = document.querySelector(`[data-tooltip-content="Revert to: ${editableEntry}"]`);
        expect(undoButton).not.toBeNull();

        await userEvent.click(undoButton!);
        expectTextInSequenceData.unprocessedMetadata(defaultReviewData.submittedData.metadata);
    });

    test('should show submitted fields that are not input fields so they can be cleared', async () => {
        const noInputKey = 'noInputField';
        const noInputValue = 'shouldNotBeHere';
        renderEditPage({
            editedData: {
                ...defaultReviewData,
                submittedData: {
                    ...defaultReviewData.submittedData,
                    metadata: { ...defaultReviewData.submittedData.metadata, [noInputKey]: noInputValue },
                },
            },
        });

        expect(screen.getByText('Unrecognized input fields')).toBeInTheDocument();
        expect(document.querySelector(`label[for="${noInputKey}"]`)).toBeTruthy();

        await userEvent.clear(screen.getByDisplayValue(noInputValue));
        expect(screen.queryByDisplayValue(noInputValue)).not.toBeInTheDocument();
        expect(document.querySelector(`label[for="${noInputKey}"]`)).toBeTruthy();
    });

    test('should not show the unknown fields section when all fields are input fields', () => {
        renderEditPage();

        expect(screen.queryByText('Unrecognized input fields')).not.toBeInTheDocument();
    });

    test('should show every error and warning once, next to its field or above the form', () => {
        const annotation = (
            from: string[],
            to: string,
            message: string,
            type: ProcessingAnnotationSourceType = 'Metadata',
        ): ProcessingAnnotation => ({
            unprocessedFields: from.map((name) => ({ name, type })),
            processedFields: [{ name: to, type }],
            message,
        });
        renderEditPage({
            inputFields: new Map([
                ['Header', ['country', 'date', 'host', 'authors', 'ageFrom', 'ageTo'].map((name) => ({ name }))],
            ]),
            editedData: {
                ...defaultReviewData,
                errors: [
                    annotation(['date'], 'date', 'date error'),
                    annotation(['host'], 'hostTaxonId', 'host error'),
                    annotation(['authors'], 'authors', 'authors missing'),
                    annotation(['main'], 'main', 'alignment error', 'NucleotideSequence'),
                    annotation(['reads.fastq.gz'], 'reads.fastq.gz', 'file error', 'File'),
                    annotation(['ageFrom', 'ageTo'], 'age', 'age error'),
                ],
                warnings: [annotation(['country', 'date'], 'displayName', 'display name warning')],
                submittedData: {
                    ...defaultReviewData.submittedData,
                    metadata: { country: 'Spain', date: '12/05/2020', host: 'Human' },
                },
                processedData: {
                    ...defaultReviewData.processedData,
                    metadata: { country: 'Spain', date: null, hostTaxonId: null, authors: null, displayName: 'name' },
                },
            },
        });

        const form = within(screen.getByRole('table'));
        const expectNextToField = (field: string, message: string) =>
            expect(form.getByText(message).closest('tr')?.previousElementSibling).toBe(
                form.getByLabelText(field).closest('tr'),
            );
        expectNextToField('date', 'date error');
        expectNextToField('host', 'host error');
        expectNextToField('authors', 'authors missing');

        const messagesAboveForm = (testId: string) =>
            screen.getAllByTestId(testId).map((element) => element.textContent);
        expect(messagesAboveForm('processing-error')).toEqual([
            'Error: main: alignment error',
            'Error: reads.fastq.gz: file error',
            'Error: age: age error',
        ]);
        expect(messagesAboveForm('processing-warning')).toEqual(['Warning: displayName: display name warning']);
        expect(form.queryByText(/alignment error|file error|age error|display name warning/)).not.toBeInTheDocument();
    });

    test('should say what to enter below an error', () => {
        renderEditPage({
            inputFields: new Map([
                ['Header', [{ name: metadataKey, options: [{ name: 'Canada' }], example: 'Canada' }]],
            ]),
        });

        expect(screen.getByText('errorMessage Choose a value from the list.')).toBeInTheDocument();
        expect(screen.getByText('Example: Canada')).toBeInTheDocument();
    });

    test('should show a field without error colours once it was edited', async () => {
        renderEditPage();
        const input = screen.getByDisplayValue(editableEntry);
        expect(input).toHaveClass('bg-red-50');

        await userEvent.type(input, 'x');
        expect(input).not.toHaveClass('bg-red-50');
        expect(screen.getByText('errorMessage')).toBeInTheDocument();

        await userEvent.type(input, '{Backspace}');
        expect(input).toHaveClass('bg-red-50');
    });

    test('should not show a list above the form when every message is next to its field', () => {
        renderEditPage();

        expect(screen.queryByText('Errors and warnings that are not about a single field')).not.toBeInTheDocument();
    });

    test('should refuse to submit edits when the sequence was discarded', async () => {
        renderEditPage();

        await userEvent.click(screen.getByRole('button', { name: 'Discard file' }));
        await userEvent.click(screen.getByRole('button', { name: 'Submit edits and proceed to Approval' }));
        await userEvent.click(screen.getByRole('button', { name: 'Confirm' }));

        expect(
            await screen.findByText(
                `Submissions for organism '${testOrganism}' must contain at least one consensus sequence.`,
            ),
        ).toBeVisible();
    });

    test('shows the revoked warning when revising an entry whose latest version is a revocation', () => {
        renderEditPage({ editedData: revisionData, sequenceEntryHistory: revokedHistory });

        expect(screen.getByText(REVOKED_WARNING)).toBeVisible();
    });

    test('shows no revoked warning when revising an entry whose latest version is not a revocation', () => {
        renderEditPage({ editedData: revisionData, sequenceEntryHistory: revisedHistory });

        expect(screen.queryByText(REVOKED_WARNING)).not.toBeInTheDocument();
    });

    test('shows the not latest version warning when revising from an earlier version', () => {
        renderEditPage({ editedData: revisionData, sequenceEntryHistory: revisedHistory });

        expect(screen.getByText(NOT_LATEST_WARNING)).toBeVisible();
        expect(screen.getByRole('link', { name: 'here' })).toBeVisible();
    });

    test('shows no not latest version warning when revising from the latest version', () => {
        renderEditPage({
            editedData: { ...revisionData, version: 2 },
            sequenceEntryHistory: revisedHistory,
        });

        expect(screen.queryByText(NOT_LATEST_WARNING)).not.toBeInTheDocument();
    });
});

const expectTextInSequenceData = {
    unprocessedMetadata: (metadata: SubmittedMetadataRecord): void =>
        Object.entries(metadata).forEach(([key, value]) => {
            const label = document.querySelector(`label[for="${key}"]`);
            expect(label).toBeTruthy();
            expect(screen.getByDisplayValue(value)).toBeInTheDocument();
        }),
};

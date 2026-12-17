import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { beforeEach, describe, expect, test, vi } from 'vitest';

import { EnaSubmissionCandidatesSection } from './EnaSubmissionCandidatesSection';
import { testAccessToken, testConfig, testServer } from '../../../vitest.setup';

const TOTAL_COUNT = 25;

describe('EnaSubmissionCandidatesSection', () => {
    beforeEach(() => {
        testServer.use(
            http.get(`${testConfig.public.backendUrl}/admin/get-ena-submission-candidates`, ({ request }) => {
                const params = new URL(request.url).searchParams;
                const accessionVersion = `LOC_${params.get('organism')}_${params.get('page')}.1`;
                return Response.json({
                    totalCount: TOTAL_COUNT,
                    entries: {
                        [accessionVersion]: {
                            organism: params.get('organism'),
                            hasSubmitterProvidedEnaMetadata: params.get('page') === '1',
                            metadata: {
                                submissionId: 'sample1',
                                groupId: 2,
                                groupName: 'Test group',
                                releasedDate: '2026-01-01',
                                country: null,
                            },
                            unalignedNucleotideSequences: { main: 'ACTG' },
                        },
                    },
                });
            }),
        );
    });

    const renderSection = (submissionEnabled = true) =>
        render(
            <EnaSubmissionCandidatesSection
                organisms={[
                    { key: 'org1', displayName: 'Organism 1' },
                    { key: 'org2', displayName: 'Organism 2' },
                ]}
                clientConfig={testConfig.public}
                accessToken={testAccessToken}
                submissionEnabled={submissionEnabled}
            />,
        );

    test('shows the candidates and switches pages', async () => {
        renderSection();
        expect(await screen.findByRole('link', { name: 'LOC_org1_0.1' })).toBeVisible();
        expect(screen.getByText('Test group (2)')).toBeVisible();
        expect(screen.getByText(`Total: ${TOTAL_COUNT}`)).toBeVisible();
        expect(screen.queryByText('Yes, please check')).not.toBeInTheDocument();

        await userEvent.click(screen.getByRole('button', { name: 'Go to page 2' }));

        expect(await screen.findByRole('link', { name: 'LOC_org1_1.1' })).toBeVisible();
        expect(screen.getByText('Yes, please check')).toBeVisible();
    });

    test('goes back to the first page when the organism changes', async () => {
        renderSection();
        await userEvent.click(await screen.findByRole('button', { name: 'Go to page 2' }));
        await userEvent.selectOptions(screen.getByRole('combobox'), 'Organism 2');
        expect(await screen.findByRole('link', { name: 'LOC_org2_0.1' })).toBeVisible();
    });

    test('submits the edited JSON of the selected candidates', async () => {
        const submitted = vi.fn<(body: unknown) => void>();
        testServer.use(
            http.post('*/admin/submit-to-ena', async ({ request }) => {
                submitted(await request.json());
                return Response.json({ inserted: ['LOC_org1_1.1'] });
            }),
        );
        renderSection();
        await userEvent.click(await screen.findByRole('button', { name: 'Go to page 2' }));
        const checkbox = await screen.findByRole('checkbox', { name: 'Select LOC_org1_1.1' });
        expect(screen.getByRole('button', { name: 'Review and submit 0 selected to ENA' })).toBeDisabled();
        await userEvent.click(checkbox);
        await userEvent.click(screen.getByRole('button', { name: 'Review and submit 1 selected to ENA' }));

        const textarea = await screen.findByRole<HTMLTextAreaElement>('textbox', { name: 'Entries to submit' });
        const editedJson = textarea.value.replace('"country": null', '"country": "Switzerland"');
        fireEvent.change(textarea, { target: { value: editedJson } });
        await userEvent.click(screen.getByRole('button', { name: 'Submit' }));

        await waitFor(() => expect(textarea).not.toBeInTheDocument());
        expect(submitted).toHaveBeenCalledExactlyOnceWith({
            organism: 'org1',
            page: 1,
            entries: JSON.parse(editedJson),
        });
        expect(editedJson).toContain('Switzerland');
        expect(checkbox).not.toBeChecked();
    });

    test.each([
        ['invalid JSON', '{'],
        ['missing fields', '{"LOC_org1_0.1": {}}'],
    ])('keeps the edits and sends nothing on %s', async (_, invalidJson) => {
        const submitted = vi.fn<() => void>();
        testServer.use(
            http.post('*/admin/submit-to-ena', () => {
                submitted();
                return Response.json({ inserted: [] });
            }),
        );
        renderSection();
        await userEvent.click(await screen.findByRole('checkbox', { name: 'Select LOC_org1_0.1' }));
        await userEvent.click(screen.getByRole('button', { name: 'Review and submit 1 selected to ENA' }));
        const textarea = await screen.findByRole('textbox', { name: 'Entries to submit' });
        fireEvent.change(textarea, { target: { value: invalidJson } });
        await userEvent.click(screen.getByRole('button', { name: 'Submit' }));

        expect(await screen.findByText(/Failed to submit to ENA/)).toBeVisible();
        expect(textarea).toHaveValue(invalidJson);
        expect(submitted).not.toHaveBeenCalled();
    });

    test('clears the selection when the page changes', async () => {
        renderSection();
        await userEvent.click(await screen.findByRole('checkbox', { name: 'Select all on this page' }));
        expect(screen.getByRole('button', { name: 'Review and submit 1 selected to ENA' })).toBeEnabled();

        await userEvent.click(screen.getByRole('button', { name: 'Go to page 2' }));
        await userEvent.click(await screen.findByRole('button', { name: 'Go to page 1' }));

        expect(await screen.findByRole('checkbox', { name: 'Select LOC_org1_0.1' })).not.toBeChecked();
    });

    test('only shows the candidates if submission is not enabled', async () => {
        renderSection(false);
        expect(await screen.findByRole('link', { name: 'LOC_org1_0.1' })).toBeVisible();
        expect(screen.queryByRole('checkbox')).not.toBeInTheDocument();
        expect(screen.queryByRole('button', { name: /to ENA/ })).not.toBeInTheDocument();
    });
});

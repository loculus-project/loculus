import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { beforeEach, describe, expect, test } from 'vitest';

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
        render(
            <EnaSubmissionCandidatesSection
                organisms={[
                    { key: 'org1', displayName: 'Organism 1' },
                    { key: 'org2', displayName: 'Organism 2' },
                ]}
                clientConfig={testConfig.public}
                accessToken={testAccessToken}
            />,
        );
    });

    test('shows the candidates and switches pages', async () => {
        expect(await screen.findByRole('link', { name: 'LOC_org1_0.1' })).toBeVisible();
        expect(screen.getByText('Test group (2)')).toBeVisible();
        expect(screen.getByText(`Total: ${TOTAL_COUNT}`)).toBeVisible();
        expect(screen.queryByText('Yes, please check')).not.toBeInTheDocument();

        await userEvent.click(screen.getByRole('button', { name: 'Go to page 2' }));

        expect(await screen.findByRole('link', { name: 'LOC_org1_1.1' })).toBeVisible();
        expect(screen.getByText('Yes, please check')).toBeVisible();
    });

    test('goes back to the first page when the organism changes', async () => {
        await userEvent.click(await screen.findByRole('button', { name: 'Go to page 2' }));
        await userEvent.selectOptions(screen.getByRole('combobox'), 'Organism 2');
        expect(await screen.findByRole('link', { name: 'LOC_org2_0.1' })).toBeVisible();
    });
});

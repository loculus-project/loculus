import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { describe, expect, test } from 'vitest';

import { EnaSubmissionStatusSection } from './EnaSubmissionStatusSection';
import { testServer } from '../../../vitest.setup';

describe('EnaSubmissionStatusSection', () => {
    test('shows the status and errors, and goes back to the first page when the filter changes', async () => {
        testServer.use(
            http.get('*/admin/ena-submissions', ({ request }) => {
                const params = new URL(request.url).searchParams;
                return Response.json({
                    totalCount: 25,
                    submissions: [
                        {
                            accession: `LOC_${params.get('page')}_${params.get('onlyErrors')}`,
                            version: 1,
                            organism: 'west-nile',
                            groupId: 2,
                            startedAt: '2026-01-02T03:04:05.678',
                            statusAll: 'SUBMITTED_PROJECT',
                            project: { status: 'SUBMITTED', errors: null },
                            sample: { status: 'HAS_ERRORS', errors: ['rejected by ENA'] },
                            rawReads: null,
                            assembly: null,
                        },
                    ],
                });
            }),
        );
        render(<EnaSubmissionStatusSection />);

        expect(await screen.findByRole('link', { name: 'LOC_0_false.1' })).toBeVisible();
        expect(screen.getAllByRole('cell').map((cell) => cell.textContent)).toEqual([
            'LOC_0_false.1',
            'west-nile',
            '2',
            '2026-01-02 03:04',
            'SUBMITTED_PROJECT',
            'SUBMITTED',
            'HAS_ERRORSrejected by ENA',
            '-',
            '-',
        ]);

        await userEvent.click(screen.getByRole('button', { name: 'Go to page 2' }));
        expect(await screen.findByRole('link', { name: 'LOC_1_false.1' })).toBeVisible();

        await userEvent.click(screen.getByRole('checkbox', { name: 'Only show submissions with errors' }));
        expect(await screen.findByRole('link', { name: 'LOC_0_true.1' })).toBeVisible();
    });

    test('shows the error message if loading fails', async () => {
        const problem = { title: 'Forbidden', status: 403, detail: 'Not a superuser' };
        testServer.use(http.get('*/admin/ena-submissions', () => Response.json(problem, { status: 403 })));
        render(<EnaSubmissionStatusSection />);
        expect(await screen.findByText(/Not a superuser/, undefined, { timeout: 10_000 })).toBeVisible();
    }, 15_000);
});

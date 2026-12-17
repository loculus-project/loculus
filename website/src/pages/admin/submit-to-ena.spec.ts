/* eslint-disable @typescript-eslint/naming-convention -- accession versions are used as object keys */
import type { APIContext } from 'astro';
import { http } from 'msw';
import { beforeEach, describe, expect, test, vi } from 'vitest';

import { POST } from './submit-to-ena';
import { testAccessToken, testConfig, testOrganism, testServer } from '../../../vitest.setup';
import { getRuntimeConfig } from '../../config';

vi.mock('../../config', () => ({ getRuntimeConfig: vi.fn() }));

const candidatesUrl = `${testConfig.serverSide.backendUrl}/admin/get-ena-submission-candidates`;
const podUrl = `${testConfig.serverSide.enaDepositionUrl}/submit`;

const candidate = (country: string) => ({
    organism: testOrganism,
    hasSubmitterProvidedEnaMetadata: false,
    metadata: { submissionId: 'sample', groupId: 2, groupName: 'Group', releasedDate: '2026-01-01', country },
    unalignedNucleotideSequences: { main: 'ACTG', other: null },
});
const entries = { 'LOC_1.1': candidate('Switzerland'), 'LOC_2.1': candidate('Germany') };

const loggedIn: Session = {
    isLoggedIn: true,
    token: { accessToken: testAccessToken, refreshToken: 'refresh' },
};
const validRequest = { organism: testOrganism, page: 1, entries: { 'LOC_1.1': candidate('edited') } };

const callRoute = (body: unknown = validRequest, session: Session = loggedIn) =>
    POST({
        request: new Request('http://localhost/admin/submit-to-ena', { method: 'POST', body: JSON.stringify(body) }),
        locals: { session },
    } as unknown as APIContext) as Promise<Response>;

describe('POST /admin/submit-to-ena', () => {
    const backendRequest = vi.fn<(request: Request) => void>();
    const podRequest = vi.fn<(body: unknown) => void>();

    beforeEach(() => {
        backendRequest.mockReset();
        podRequest.mockReset();
        vi.mocked(getRuntimeConfig).mockReturnValue(testConfig);
        testServer.use(
            http.get(candidatesUrl, ({ request }) => {
                backendRequest(request);
                return Response.json({ totalCount: 22, entries });
            }),
            http.post(podUrl, async ({ request }) => {
                podRequest(await request.json());
                return Response.json({ status: 'ok', inserted: ['LOC_1.1'] });
            }),
        );
    });

    test('sends the edited entries to the pod', async () => {
        const response = await callRoute();

        expect(response.status).toBe(200);
        expect(await response.json()).toEqual({ inserted: ['LOC_1.1'] });
        expect(podRequest).toHaveBeenCalledExactlyOnceWith(validRequest.entries);

        const request = backendRequest.mock.calls[0][0];
        expect(request.headers.get('Authorization')).toBe(`Bearer ${testAccessToken}`);
        expect(Object.fromEntries(new URL(request.url).searchParams)).toEqual({
            organism: testOrganism,
            page: '1',
            size: '20',
        });
    });

    test('sends nothing to the pod if the backend rejects the user', async () => {
        const problem = { title: 'Forbidden', status: 403, detail: 'Not a superuser' };
        testServer.use(http.get(candidatesUrl, () => Response.json(problem, { status: 403 })));

        const response = await callRoute();

        expect(response.status).toBe(403);
        expect(await response.json()).toMatchObject(problem);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('rejects users that are not logged in', async () => {
        expect((await callRoute(validRequest, { isLoggedIn: false })).status).toBe(401);
        expect(backendRequest).not.toHaveBeenCalled();
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('rejects invalid requests', async () => {
        expect((await callRoute({ ...validRequest, entries: { 'LOC_1.1': {} } })).status).toBe(400);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('sends nothing to the pod if one of the entries is not on the page', async () => {
        const requestEntries = { ...validRequest.entries, 'LOC_3.1': candidate('Switzerland') };
        expect((await callRoute({ ...validRequest, entries: requestEntries })).status).toBe(409);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('forwards the error message of the pod', async () => {
        const detail = 'Organism is not configured for ENA deposition';
        testServer.use(http.post(podUrl, () => Response.json({ detail }, { status: 422 })));

        const response = await callRoute();

        expect(response.status).toBe(422);
        expect(await response.json()).toMatchObject({ status: 422, detail });
    });

    test('returns 502 if the pod is not reachable', async () => {
        testServer.use(http.post(podUrl, () => Response.error()));
        expect((await callRoute()).status).toBe(502);
    });

    test('returns 404 if ENA submission is not enabled', async () => {
        vi.mocked(getRuntimeConfig).mockReturnValue({
            ...testConfig,
            serverSide: { ...testConfig.serverSide, enaDepositionUrl: undefined },
        });
        expect((await callRoute()).status).toBe(404);
        expect(backendRequest).not.toHaveBeenCalled();
    });
});

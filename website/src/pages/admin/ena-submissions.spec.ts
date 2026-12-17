import type { APIContext } from 'astro';
import { http } from 'msw';
import { beforeEach, describe, expect, test, vi } from 'vitest';

import { GET } from './ena-submissions';
import { testAccessToken, testConfig, testServer } from '../../../vitest.setup';
import { getRuntimeConfig } from '../../config';

vi.mock('../../config', () => ({ getRuntimeConfig: vi.fn() }));

const accessCheckUrl = `${testConfig.serverSide.backendUrl}/admin/current-pipeline-versions`;
const podUrl = `${testConfig.serverSide.enaDepositionUrl}/submissions`;
const podResponse = { totalCount: 0, submissions: [] };

const loggedIn: Session = {
    isLoggedIn: true,
    token: { accessToken: testAccessToken, refreshToken: 'refresh' },
};

const callRoute = (query = 'page=1&onlyErrors=true', session: Session = loggedIn) =>
    GET({
        request: new Request(`http://localhost/admin/ena-submissions?${query}`),
        locals: { session },
    } as unknown as APIContext) as Promise<Response>;

describe('GET /admin/ena-submissions', () => {
    const backendRequest = vi.fn<(authorization: string | null) => void>();
    const podRequest = vi.fn<(params: object) => void>();

    beforeEach(() => {
        backendRequest.mockReset();
        podRequest.mockReset();
        vi.mocked(getRuntimeConfig).mockReturnValue(testConfig);
        testServer.use(
            http.get(accessCheckUrl, ({ request }) => {
                backendRequest(request.headers.get('Authorization'));
                return Response.json({});
            }),
            http.get(podUrl, ({ request }) => {
                podRequest(Object.fromEntries(new URL(request.url).searchParams));
                return Response.json(podResponse);
            }),
        );
    });

    test('returns the submissions of the pod', async () => {
        const response = await callRoute();

        expect(response.status).toBe(200);
        expect(await response.json()).toEqual(podResponse);
        expect(backendRequest).toHaveBeenCalledExactlyOnceWith(`Bearer ${testAccessToken}`);
        expect(podRequest).toHaveBeenCalledExactlyOnceWith({ page: '1', onlyErrors: 'true', size: '20' });
    });

    test('does not call the pod if the backend rejects the user', async () => {
        const problem = { title: 'Forbidden', status: 403, detail: 'Not a superuser' };
        testServer.use(http.get(accessCheckUrl, () => Response.json(problem, { status: 403 })));

        const response = await callRoute();

        expect(response.status).toBe(403);
        expect(await response.json()).toMatchObject(problem);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('rejects users that are not logged in', async () => {
        expect((await callRoute(undefined, { isLoggedIn: false })).status).toBe(401);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('rejects invalid requests', async () => {
        expect((await callRoute('page=-1&onlyErrors=true')).status).toBe(400);
        expect(podRequest).not.toHaveBeenCalled();
    });

    test('returns 502 if the pod is not reachable', async () => {
        testServer.use(http.get(podUrl, () => Response.error()));
        expect((await callRoute()).status).toBe(502);
    });

    test('returns 404 if ENA submission is not enabled', async () => {
        vi.mocked(getRuntimeConfig).mockReturnValue({
            ...testConfig,
            serverSide: { ...testConfig.serverSide, enaDepositionUrl: undefined },
        });
        expect((await callRoute()).status).toBe(404);
    });
});

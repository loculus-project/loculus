import type { APIRoute } from 'astro';

import { getRuntimeConfig } from '../../config.ts';
import { getInstanceLogger } from '../../logger.ts';
import { enaDepositionApi } from '../../services/enaDepositionApi.ts';
import { withResult } from '../../services/result.ts';
import { serverBackendApi } from '../../services/serverApi.ts';
import { ENA_SUBMISSIONS_PAGE_SIZE } from '../../settings.ts';
import { enaSubmissionStatusesRequest } from '../../types/backend.ts';
import { getAccessToken } from '../../utils/getAccessToken.ts';
import { problemResponse } from '../../utils/problemResponse.ts';

const logger = getInstanceLogger('ena-submissions');

/** Returns a page of the submissions of the ena-deposition pod with their status. */
export const GET: APIRoute = async ({ request, locals }) => {
    const { enaDepositionUrl } = getRuntimeConfig().serverSide;
    if (enaDepositionUrl === undefined) {
        return errorResponse(404, 'ENA submission is not enabled on this instance');
    }

    const accessToken = getAccessToken(locals.session);
    if (accessToken === undefined) {
        return errorResponse(401, 'You must be logged in');
    }

    const params = enaSubmissionStatusesRequest.safeParse(Object.fromEntries(new URL(request.url).searchParams));
    if (!params.success) {
        return errorResponse(400, `Invalid request: ${params.error.message}`);
    }

    // The pod has no authentication. The response of this backend endpoint is not used, it is only called as access
    // check: the backend rejects the request if the user is not a superuser.
    const accessCheck = await serverBackendApi(accessToken).getCurrentPipelineVersions();
    if (accessCheck.isErr()) {
        return problemResponse(accessCheck.error);
    }

    const enaDeposition = withResult(enaDepositionApi(enaDepositionUrl), { logger, serviceName: 'ena-deposition' });
    const submissions = await enaDeposition.getSubmissions({ ...params.data, size: ENA_SUBMISSIONS_PAGE_SIZE });
    return submissions.match((value) => Response.json(value), problemResponse);
};

function errorResponse(status: number, detail: string): Response {
    return problemResponse({ title: 'Failed to load ENA submissions', status, detail });
}

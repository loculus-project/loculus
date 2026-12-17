import type { APIRoute } from 'astro';

import { getRuntimeConfig } from '../../config.ts';
import { getInstanceLogger } from '../../logger.ts';
import { enaDepositionApi } from '../../services/enaDepositionApi.ts';
import { withResult } from '../../services/result.ts';
import { serverBackendApi } from '../../services/serverApi.ts';
import { ENA_SUBMISSION_CANDIDATES_PAGE_SIZE } from '../../settings.ts';
import { type ProblemDetail, submitToEnaRequest } from '../../types/backend.ts';
import { getAccessToken } from '../../utils/getAccessToken.ts';

const logger = getInstanceLogger('submit-to-ena');

/**
 * Sends the selected ENA submission candidates to the ena-deposition pod, which has no authentication.
 *
 * Loading the candidates from the backend is also the access check: the backend rejects the request if the user is not
 * a superuser. Don't send anything to the pod that was not returned by the backend for this user.
 */
export const POST: APIRoute = async ({ request, locals }) => {
    const { enaDepositionUrl } = getRuntimeConfig().serverSide;
    if (enaDepositionUrl === undefined) {
        return errorResponse(404, 'ENA submission is not enabled on this instance');
    }

    const accessToken = getAccessToken(locals.session);
    if (accessToken === undefined) {
        return errorResponse(401, 'You must be logged in');
    }

    const parsedRequest = submitToEnaRequest.safeParse(await request.json().catch(() => undefined));
    if (!parsedRequest.success) {
        return errorResponse(400, `Invalid request: ${parsedRequest.error.message}`);
    }
    const { organism, page, accessionVersions } = parsedRequest.data;

    const candidatesResult = await serverBackendApi(accessToken).getEnaSubmissionCandidates({
        organism,
        page,
        size: ENA_SUBMISSION_CANDIDATES_PAGE_SIZE,
    });
    if (candidatesResult.isErr()) {
        return problemResponse(candidatesResult.error);
    }

    const selectedEntries = Object.fromEntries(
        Object.entries(candidatesResult.value.entries).filter(([accessionVersion]) =>
            accessionVersions.includes(accessionVersion),
        ),
    );
    if (Object.keys(selectedEntries).length === 0) {
        return errorResponse(409, 'The selected sequences are no longer on this page, please reload the list');
    }

    const enaDeposition = withResult(enaDepositionApi(enaDepositionUrl), { logger, serviceName: 'ena-deposition' });
    const submitResult = await enaDeposition.submit(selectedEntries);
    if (submitResult.isErr()) {
        return problemResponse(submitResult.error);
    }

    logger.info(`Added to the ENA submission queue: ${submitResult.value.inserted.join(', ')}`);
    return Response.json(submitResult.value);
};

function errorResponse(status: number, detail: string): Response {
    return problemResponse({ title: 'Failed to submit to ENA', status, detail });
}

/** The status is 0 if the service did not respond or the response was invalid */
function problemResponse(problem: ProblemDetail): Response {
    const status = problem.status === 0 ? 502 : problem.status;
    return Response.json({ ...problem, status }, { status });
}

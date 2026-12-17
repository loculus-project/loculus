import { isAxiosError } from 'axios';

import { ProblemDetailError, sendRequest } from './apiRequest.ts';
import { routes } from '../routes/routes.ts';
import {
    type EnaSubmissionCandidates,
    type EnaSubmissionStatuses,
    enaSubmissionStatuses,
    type EnaSubmissionStatusesRequest,
    type SubmitToEnaRequest,
    type SubmitToEnaResponse,
    submitToEnaResponse,
} from '../types/backend.ts';

/** The API of the ena-deposition pod. It is only reachable from within the cluster, so not from the browser. */
export function enaDepositionApi(enaDepositionUrl: string) {
    return {
        submit: async (entries: EnaSubmissionCandidates['entries']) => {
            try {
                return await sendRequest(enaDepositionUrl, {
                    method: 'post',
                    path: '/submit',
                    data: entries,
                    responseSchema: submitToEnaResponse,
                });
            } catch (error) {
                throw withPodErrorMessage(error);
            }
        },
        getSubmissions: (params: EnaSubmissionStatusesRequest & { size: number }) =>
            sendRequest(enaDepositionUrl, {
                method: 'get',
                path: '/submissions',
                params,
                responseSchema: enaSubmissionStatuses,
            }),
    };
}

/** The pod returns its error messages as `{ detail: string }`, which is not a complete problem detail */
function withPodErrorMessage(error: unknown): unknown {
    if (!isAxiosError<{ detail?: unknown } | undefined>(error) || error.response === undefined) {
        return error;
    }
    const detail = error.response.data?.detail;
    return typeof detail === 'string'
        ? new ProblemDetailError({ title: error.message, status: error.response.status, detail })
        : error;
}

/** Calls the website's own `/admin/submit-to-ena` endpoint from the browser */
export function submitToEna(request: SubmitToEnaRequest): Promise<SubmitToEnaResponse> {
    return sendRequest('', {
        method: 'post',
        path: routes.submitToEna(),
        data: request,
        responseSchema: submitToEnaResponse,
    });
}

/** Calls the website's own `/admin/ena-submissions` endpoint from the browser */
export function getEnaSubmissions(params: EnaSubmissionStatusesRequest): Promise<EnaSubmissionStatuses> {
    return sendRequest('', {
        method: 'get',
        path: routes.enaSubmissions(),
        params,
        responseSchema: enaSubmissionStatuses,
    });
}

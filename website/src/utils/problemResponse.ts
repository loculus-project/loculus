import type { ProblemDetail } from '../types/backend.ts';

/** The status is 0 if the service did not respond or the response was invalid */
export function problemResponse(problem: ProblemDetail): Response {
    const status = problem.status === 0 ? 502 : problem.status;
    return Response.json({ ...problem, status }, { status });
}

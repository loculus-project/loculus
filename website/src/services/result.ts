import { err, ok, type Result } from 'neverthrow';

import { type ApiLogger, toProblemDetail } from './apiRequest.ts';
import type { ProblemDetail } from '../types/backend.ts';

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- needed to accept functions with any parameters
type AsyncFunction = (...args: any[]) => Promise<unknown>;

export type ResultApi<Api extends Record<string, AsyncFunction>> = {
    [K in keyof Api]: (...args: Parameters<Api[K]>) => Promise<Result<Awaited<ReturnType<Api[K]>>, ProblemDetail>>;
};

/**
 * Wraps every function of a (throwing) API object so that it returns a neverthrow `Result` instead.
 * Errors are converted to a `ProblemDetail` with `toProblemDetail` and logged.
 *
 * @example
 * const backend = withResult(backendApi(url, token), { logger, serviceName: 'backend' });
 * const groups = await backend.getGroupsOfUser(); // Result<Group[], ProblemDetail>
 */
export function withResult<Api extends Record<string, AsyncFunction>>(
    api: Api,
    { logger, serviceName }: { logger: ApiLogger; serviceName: string },
): ResultApi<Api> {
    const wrapped = Object.fromEntries(
        Object.entries(api).map(([name, fn]) => [
            name,
            async (...args: unknown[]) => {
                try {
                    return ok(await fn(...args));
                } catch (error) {
                    return err(toProblemDetail(error, { logger, serviceName }));
                }
            },
        ]),
    );
    return wrapped as unknown as ResultApi<Api>;
}

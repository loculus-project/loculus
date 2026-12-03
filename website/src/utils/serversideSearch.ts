import type { SearchResponse } from './search';
import { buildSearchRequestsFromQueryState } from './searchRequests.ts';
import type { QueryState } from '../components/SearchPage/useStateSyncedWithUrlQueryParams.ts';
import { serverLapisApi } from '../services/serverApi.ts';
import type { FieldValues, Schema } from '../types/config';
import type { ReferenceGenomesInfo } from '../types/referencesGenomes.ts';

/**
 * Fetches the first view of a search page. A response is `undefined` if its request failed,
 * so that the browser fetches it again rather than showing an empty result.
 */
export const performLapisSearchQueries = async (
    state: QueryState,
    schema: Schema,
    referenceGenomesInfo: ReferenceGenomesInfo,
    hiddenFieldValues: FieldValues,
    organism: string,
): Promise<SearchResponse> => {
    const requests = buildSearchRequestsFromQueryState(state, schema, referenceGenomesInfo, hiddenFieldValues);
    const client = serverLapisApi(organism);

    const [detailsResult, aggregatedResult] = await Promise.all([
        client.details(requests.details),
        client.aggregated(requests.aggregated),
    ]);

    return {
        details: detailsResult.unwrapOr(undefined),
        aggregated: aggregatedResult.unwrapOr(undefined),
    };
};

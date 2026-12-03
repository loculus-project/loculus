import { validateSingleValue } from './extractFieldValue';
import { getSelectedReferences } from './referenceSelection.ts';
import {
    getColumnVisibilitiesFromQuery,
    MetadataFilterSchema,
    ORDER_DIRECTION_KEY,
    ORDER_KEY,
    PAGE_KEY,
} from './search';
import { getSegmentAndGeneInfo } from './sequenceTypeHelpers.ts';
import { FieldFilterSet } from '../components/SearchPage/DownloadDialog/SequenceFilters';
import type { QueryState } from '../components/SearchPage/useStateSyncedWithUrlQueryParams.ts';
import { pageSize } from '../settings';
import type { FieldValues, Schema } from '../types/config';
import type { LapisRequest } from '../types/lapis.ts';
import type { ReferenceGenomesInfo } from '../types/referencesGenomes.ts';

/** The two LAPIS requests behind a search page: the total count and one page of the table. */
export type SearchRequests = {
    aggregated: LapisRequest;
    details: LapisRequest;
};

/** Sort by the requested field if it is a visible column, otherwise by the primary key. */
export function resolveOrderByField(orderByField: string, columnsToShow: string[], primaryKey: string) {
    return columnsToShow.includes(orderByField) ? orderByField : primaryKey;
}

/**
 * Builds the search requests. The server (initial render) and the browser (`SearchFullUI`) both use it, so that the
 * browser can tell whether the server already fetched what it needs.
 */
export function buildSearchRequests({
    lapisSearchParameters,
    columnsToShow,
    primaryKey,
    orderByField,
    orderDirection,
    page,
}: {
    lapisSearchParameters: LapisRequest;
    columnsToShow: string[];
    primaryKey: string;
    orderByField: string;
    orderDirection: string;
    page: number;
}): SearchRequests {
    return {
        aggregated: { ...lapisSearchParameters, fields: [] },
        details: {
            ...lapisSearchParameters,
            fields: [...columnsToShow, primaryKey],
            limit: pageSize,
            offset: (page - 1) * pageSize,
            orderBy: [
                {
                    field: resolveOrderByField(orderByField, columnsToShow, primaryKey),
                    type: orderDirection === 'ascending' ? 'ascending' : 'descending',
                },
            ],
        },
    };
}

/** The search requests for the page state in the URL, without any client-side changes to it. */
export function buildSearchRequestsFromQueryState(
    state: QueryState,
    schema: Schema,
    referenceGenomesInfo: ReferenceGenomesInfo,
    hiddenFieldValues: FieldValues,
): SearchRequests & { page: number } {
    const selectedReferences = schema.referenceIdentifierField
        ? getSelectedReferences({
              referenceGenomesInfo,
              referenceIdentifierField: schema.referenceIdentifierField,
              state,
          })
        : undefined;

    const segmentAndGeneInfo = getSegmentAndGeneInfo(referenceGenomesInfo, selectedReferences);

    const filterSchema = new MetadataFilterSchema(schema.metadata, schema.multiFieldSearches);
    const fieldValues = filterSchema.getFieldValuesFromQuery(state, hiddenFieldValues, referenceGenomesInfo);
    const fieldFilter = new FieldFilterSet(
        filterSchema,
        fieldValues,
        hiddenFieldValues,
        segmentAndGeneInfo,
        referenceGenomesInfo,
    );

    const orderByField = ORDER_KEY in state ? validateSingleValue(state[ORDER_KEY], ORDER_KEY) : schema.defaultOrderBy;
    const orderDirection =
        ORDER_DIRECTION_KEY in state
            ? validateSingleValue(state[ORDER_DIRECTION_KEY], ORDER_DIRECTION_KEY)
            : schema.defaultOrder;
    const pageParam = PAGE_KEY in state ? validateSingleValue(state[PAGE_KEY], PAGE_KEY) : '';
    const page = pageParam ? parseInt(pageParam, 10) : 1;

    const columnVisibilities = getColumnVisibilitiesFromQuery(schema, state);
    const columnsToShow = schema.metadata
        .filter(
            (field) => columnVisibilities.get(field.name)?.isVisible(referenceGenomesInfo, selectedReferences) === true,
        )
        .map((field) => field.name);

    const requests = buildSearchRequests({
        lapisSearchParameters: fieldFilter.toApiParams(),
        columnsToShow,
        primaryKey: schema.primaryKey,
        orderByField,
        orderDirection,
        page,
    });
    return { ...requests, page };
}

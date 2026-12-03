import { hashQueryKey } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useState } from 'react';

import { Button } from '../common/Button';
import { Pagination } from '../common/Pagination';
import { DownloadDialog } from './DownloadDialog/DownloadDialog.tsx';
import {
    DownloadSubmittedDataButton,
    MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES,
} from './DownloadDialog/DownloadSubmittedDataButton.tsx';
import { DownloadUrlGenerator } from './DownloadDialog/DownloadUrlGenerator.ts';
import { LinkOutMenu } from './DownloadDialog/LinkOutMenu.tsx';
import { FieldFilterSet, SequenceEntrySelection, type SequenceFilter } from './DownloadDialog/SequenceFilters.tsx';
import { RecentSequencesBanner } from './RecentSequencesBanner.tsx';
import { SearchForm } from './SearchForm';
import { SeqPreviewModal } from './SeqPreviewModal';
import { Table } from './Table';
import { TableColumnSelectorModal } from './TableColumnSelectorModal.tsx';
import { useSearchPageState } from './useSearchPageState.ts';
import { type QueryState } from './useStateSyncedWithUrlQueryParams.ts';
import { getLapisUrl } from '../../config.ts';
import useClientFlag from '../../hooks/isClient.ts';
import { type LapisEndpoint, type LapisQueryOptions, useLapisQuery } from '../../hooks/useLapis.ts';
import { getErrorStatus } from '../../services/apiRequest.ts';
import { lapisApi } from '../../services/lapisApi.ts';
import { DATA_USE_TERMS_FIELD, pageSize } from '../../settings';
import type { Group } from '../../types/backend.ts';
import type { LinkOut, ContactConfig } from '../../types/config.ts';
import { type FieldValues, type Schema, type SequenceFlaggingConfig } from '../../types/config.ts';
import type { AggregatedResponse, DetailsResponse, LapisRequest } from '../../types/lapis.ts';
import type { ReferenceGenomesInfo } from '../../types/referencesGenomes.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { formatNumberWithDefaultLocale } from '../../utils/formatNumber.tsx';
import {
    getColumnVisibilitiesFromQuery,
    getFieldVisibilitiesFromQuery,
    MetadataFilterSchema,
} from '../../utils/search.ts';
import {
    buildSearchRequests,
    buildSearchRequestsFromQueryState,
    resolveOrderByField,
} from '../../utils/searchRequests.ts';
import { getSegmentAndGeneInfo } from '../../utils/sequenceTypeHelpers.ts';
import { EditDataUseTermsModal } from '../DataUseTerms/EditDataUseTermsModal.tsx';
import { ActiveFilters } from '../common/ActiveFilters.tsx';
import ErrorBox from '../common/ErrorBox.tsx';
import ErrorContactMessage from '../common/ErrorContactMessage.tsx';
import { Spinner } from '../common/Spinner';
import { withQueryProvider } from '../common/withQueryProvider.tsx';

export interface InnerSearchFullUIProps {
    accessToken?: string;
    referenceGenomesInfo: ReferenceGenomesInfo;
    myGroups: Group[];
    organism: string;
    clientConfig: ClientConfig;
    schema: Schema;
    hiddenFieldValues?: FieldValues;
    /** The server's response for `initialQueryDict`, or `undefined` if its request failed. */
    initialDetails: DetailsResponse | undefined;
    /** The server's response for `initialQueryDict`, or `undefined` if its request failed. */
    initialAggregated: AggregatedResponse | undefined;
    initialQueryDict: QueryState;
    showEditDataUseTermsControls?: boolean;
    dataUseTermsEnabled?: boolean;
    dataUseTermsAgreementHTML?: string;
    sequenceFlaggingConfig?: SequenceFlaggingConfig;
    linkOuts?: LinkOut[];
    contactConfig?: ContactConfig;
    groupId?: number;
    isReleasedPage: boolean;
}

const buildSequenceCountText = (sequenceCount: number) => {
    const formattedCount = formatNumberWithDefaultLocale(sequenceCount);
    const pluralSuffix = sequenceCount === 1 ? '' : 's';

    return `Search returned ${formattedCount} sequence${pluralSuffix}`;
};

/**
 * Search results are cached per request for the lifetime of the page, so that going back to an earlier
 * filter, page or order shows its results without another request. While a new request is loading,
 * the previous results stay on screen.
 */
const searchQueryOptions = {
    keepPreviousData: true,
    staleTime: Infinity,
};

/** The options for one of the search queries: seeded with the server's response if it is for the same request. */
function seededSearchQueryOptions<K extends LapisEndpoint>(
    request: LapisRequest,
    serverRequest: LapisRequest,
    serverResponse: LapisQueryOptions<K>['initialData'],
): LapisQueryOptions<K> {
    const isServerRequest = hashQueryKey([request]) === hashQueryKey([serverRequest]);
    return { ...searchQueryOptions, initialData: isServerRequest ? serverResponse : undefined };
}

const InnerSearchFullUI = ({
    accessToken,
    referenceGenomesInfo,
    myGroups,
    organism,
    clientConfig,
    schema,
    hiddenFieldValues,
    initialDetails,
    initialAggregated,
    initialQueryDict,
    showEditDataUseTermsControls = false,
    dataUseTermsEnabled = true,
    dataUseTermsAgreementHTML,
    sequenceFlaggingConfig,
    linkOuts,
    contactConfig,
    groupId,
    isReleasedPage,
}: InnerSearchFullUIProps) => {
    hiddenFieldValues ??= {};

    const metadataSchema = schema.metadata;
    const multiFieldSearches = schema.multiFieldSearches;
    const filterSchema = useMemo(
        () => new MetadataFilterSchema(metadataSchema, multiFieldSearches),
        [metadataSchema, multiFieldSearches],
    );

    const [isColumnModalOpen, setIsColumnModalOpen] = useState(false);

    const {
        state,
        previewedSeqId,
        setPreviewedSeqId,
        previewHalfScreen,
        setPreviewHalfScreen,
        referenceSelection,
        page,
        setPage,
        setSomeFieldValues,
        removeFilter,
        orderByField: orderByFieldCandidate,
        orderDirection,
        setOrderByField,
        setOrderDirection,
        setASearchVisibility,
        setAColumnVisibility,
    } = useSearchPageState({ initialQueryDict, schema, hiddenFieldValues, filterSchema, referenceGenomesInfo });

    const searchVisibilities = useMemo(() => {
        return getFieldVisibilitiesFromQuery(schema, state);
    }, [schema, state]);

    const columnVisibilities = useMemo(() => getColumnVisibilitiesFromQuery(schema, state), [schema, state]);

    const columnsToShow = useMemo(() => {
        return schema.metadata
            .filter(
                (field) =>
                    columnVisibilities
                        .get(field.name)
                        ?.isVisible(referenceGenomesInfo, referenceSelection?.selectedReferences) === true,
            )
            .map((field) => field.name);
    }, [schema.metadata, columnVisibilities, referenceSelection?.selectedReferences, referenceGenomesInfo]);

    const orderByField = resolveOrderByField(orderByFieldCandidate, columnsToShow, schema.primaryKey);

    /**
     * The `fieldValues` are the values of the search fields.
     * The values are initially loaded from the default values set in `hiddenFieldValues`
     * and the initial `state` (URL search params).
     */
    const fieldValues = useMemo(() => {
        return filterSchema.getFieldValuesFromQuery(state, hiddenFieldValues, referenceGenomesInfo);
    }, [state, hiddenFieldValues, filterSchema, referenceGenomesInfo]);

    useEffect(() => {
        if (showEditDataUseTermsControls && dataUseTermsEnabled) {
            setAColumnVisibility(DATA_USE_TERMS_FIELD, true);
        }
    }, []);

    const lapisUrl = getLapisUrl(clientConfig, organism);
    const downloadUrlGenerator = new DownloadUrlGenerator(
        organism,
        lapisUrl,
        dataUseTermsEnabled,
        schema.richFastaHeaderFields,
    );

    const [selectedSeqs, setSelectedSeqs] = useState(new Set<string>());
    const sequencesSelected = selectedSeqs.size > 0;
    const clearSelectedSeqs = () => setSelectedSeqs(new Set());

    const segmentAndGeneInfo = useMemo(
        () => getSegmentAndGeneInfo(referenceGenomesInfo, referenceSelection?.selectedReferences),
        [referenceGenomesInfo, referenceSelection?.selectedReferences],
    );

    const tableFilter = useMemo(
        () =>
            new FieldFilterSet(filterSchema, fieldValues, hiddenFieldValues, segmentAndGeneInfo, referenceGenomesInfo),
        [fieldValues, hiddenFieldValues, referenceGenomesInfo, filterSchema],
    );

    /**
     * The `lapisSearchParameters` are derived from the `fieldValues` (the search boxes).
     * Some values are modified slightly or expanded based on field definitions.
     */
    const lapisSearchParameters = useMemo(() => tableFilter.toApiParams(), [tableFilter]);

    const downloadFilter: SequenceFilter = sequencesSelected ? new SequenceEntrySelection(selectedSeqs) : tableFilter;

    // What the server fetched for the initial render, to seed the queries with
    const [serverRequests] = useState(() =>
        buildSearchRequestsFromQueryState(initialQueryDict, schema, referenceGenomesInfo, hiddenFieldValues),
    );

    const searchRequests = useMemo(
        () =>
            buildSearchRequests({
                lapisSearchParameters,
                columnsToShow,
                primaryKey: schema.primaryKey,
                orderByField,
                orderDirection,
                page,
            }),
        [lapisSearchParameters, columnsToShow, schema.primaryKey, orderByField, orderDirection, page],
    );

    const aggregatedQuery = useLapisQuery(
        lapisUrl,
        'aggregated',
        searchRequests.aggregated,
        seededSearchQueryOptions<'aggregated'>(searchRequests.aggregated, serverRequests.aggregated, initialAggregated),
    );
    // An invalid page is reset to 1 below, once the count is known
    const isValidPage = page >= 1;
    const detailsQuery = useLapisQuery(lapisUrl, 'details', searchRequests.details, {
        ...seededSearchQueryOptions<'details'>(
            searchRequests.details,
            serverRequests.details,
            isValidPage ? initialDetails : undefined,
        ),
        enabled: isValidPage,
    });

    /** The count for the current filter; `undefined` while it is loading. */
    const totalSequences = aggregatedQuery.isPreviousData ? undefined : aggregatedQuery.data?.data[0].count;
    /** The count on screen: while a new count is loading, the previous one. */
    const displayedCount = aggregatedQuery.data?.data[0].count ?? initialAggregated?.data[0].count ?? 0;

    useEffect(() => {
        if (totalSequences === undefined) return;
        const lastPage = Math.max(1, Math.ceil(totalSequences / pageSize));
        if (!(page >= 1 && page <= lastPage)) setPage(1);
    }, [totalSequences, pageSize, page, setPage]);
    const linkOutSequenceCount = downloadFilter.sequenceCount() ?? totalSequences;

    const fetchAccessions = useCallback(async (): Promise<string[]> => {
        const response = await lapisApi(lapisUrl).details({
            ...lapisSearchParameters,
            fields: [schema.primaryKey],
            limit: MAX_SUBMITTED_DATA_DOWNLOAD_ENTRIES + 1,
        });
        return response.data.map((item) => String(item[schema.primaryKey]));
    }, [lapisUrl, lapisSearchParameters, schema.primaryKey]);

    const isClient = useClientFlag();
    const hasLoadedResults = detailsQuery.data !== undefined && aggregatedQuery.data !== undefined;
    const isLoadingResults =
        detailsQuery.isFetching || aggregatedQuery.isFetching || detailsQuery.isPaused || aggregatedQuery.isPaused;

    const showMutationSearch = schema.submissionDataTypes.consensusSequences;

    return (
        <div className='flex flex-col md:flex-row gap-4'>
            <TableColumnSelectorModal
                isOpen={isColumnModalOpen}
                onClose={() => setIsColumnModalOpen(!isColumnModalOpen)}
                schema={schema}
                columnVisibilities={columnVisibilities}
                setAColumnVisibility={setAColumnVisibility}
                selectedReferenceNames={referenceSelection?.selectedReferences}
                referenceGenomesInfo={referenceGenomesInfo}
            />
            <SeqPreviewModal
                key={previewedSeqId ?? 'seq-modal'}
                seqId={previewedSeqId ?? ''}
                accessToken={accessToken}
                isOpen={Boolean(previewedSeqId)}
                onClose={() => setPreviewedSeqId(null)}
                referenceGenomesInfo={referenceGenomesInfo}
                myGroups={myGroups}
                isHalfScreen={previewHalfScreen}
                setIsHalfScreen={setPreviewHalfScreen}
                setPreviewedSeqId={(seqId: string | null) => setPreviewedSeqId(seqId)}
                sequenceFlaggingConfig={sequenceFlaggingConfig}
            />
            <div className='md:w-[18rem]'>
                <SearchForm
                    organism={organism}
                    clientConfig={clientConfig}
                    referenceGenomesInfo={referenceGenomesInfo}
                    fieldValues={fieldValues}
                    setSomeFieldValues={setSomeFieldValues}
                    filterSchema={filterSchema}
                    lapisUrl={lapisUrl}
                    searchVisibilities={searchVisibilities}
                    setASearchVisibility={setASearchVisibility}
                    lapisSearchParameters={lapisSearchParameters}
                    showMutationSearch={showMutationSearch}
                    referenceSelection={referenceSelection}
                />
            </div>
            <div
                className='flex-1 min-w-0'
                style={{ paddingBottom: Boolean(previewedSeqId) && previewHalfScreen ? '50vh' : '0' }}
            >
                <RecentSequencesBanner organism={organism} />

                {(detailsQuery.isError || aggregatedQuery.isError) &&
                    ([aggregatedQuery.error, detailsQuery.error].some((e) => getErrorStatus(e) === 503) ? (
                        <div className='p-3 rounded-lg text-lg text-gray-700 text-italic'>
                            {' '}
                            The retrieval database is currently initializing – please check back later.
                        </div>
                    ) : (
                        <div className='bg-red-400 p-3 rounded-lg'>
                            <p>There was an error loading the data</p>
                            <details>
                                <summary className='text-xs cursor-pointer py-2'>More details</summary>
                                <p className='text-xs'>{JSON.stringify(detailsQuery.error)}</p>

                                <p>{detailsQuery.error?.message}</p>
                                <p>{aggregatedQuery.error?.message}</p>
                            </details>
                        </div>
                    ))}
                {(detailsQuery.isPaused || aggregatedQuery.isPaused) && (
                    <ErrorBox title='Connection problem'>
                        <div className='space-y-2 mt-2'>
                            <p>
                                The browser thinks you are offline. This will affect site usage, and many features may
                                not work. If you are actually online, please try using a different browser.
                            </p>
                            <ErrorContactMessage {...contactConfig} />
                        </div>
                    </ErrorBox>
                )}

                <div
                    className={`
                        ${
                            !(isClient && hasLoadedResults)
                                ? 'cursor-wait pointer-events-none'
                                : isLoadingResults
                                  ? 'opacity-50 pointer-events-none'
                                  : ''
                        }
                        `}
                >
                    {!tableFilter.isEmpty() && (
                        <div className='pt-3 pb-2'>
                            <ActiveFilters sequenceFilter={tableFilter} removeFilter={removeFilter} />
                        </div>
                    )}
                    <div className='text-sm text-gray-800 mb-6 justify-between flex flex-wrap gap-4'>
                        <div className='mt-auto'>
                            {buildSequenceCountText(displayedCount)}
                            {isLoadingResults || !hasLoadedResults ? (
                                <span className='ml-3 appearSlowly inline-block'>
                                    <Spinner size='xs' />
                                </span>
                            ) : null}
                        </div>
                        <div className='flex flex-wrap justify-start gap-2'>
                            {showEditDataUseTermsControls && dataUseTermsEnabled && (
                                <EditDataUseTermsModal
                                    lapisUrl={lapisUrl}
                                    clientConfig={clientConfig}
                                    accessToken={accessToken}
                                    sequenceFilter={downloadFilter}
                                />
                            )}
                            <Button
                                className='mr-2 underline text-primary-700 hover:text-primary-500'
                                onClick={() => setIsColumnModalOpen(true)}
                            >
                                Customize columns
                            </Button>
                            {sequencesSelected ? (
                                <Button
                                    className='mr-2 underline text-primary-700 hover:text-primary-500'
                                    onClick={clearSelectedSeqs}
                                >
                                    Clear selection
                                </Button>
                            ) : null}

                            <DownloadDialog
                                downloadUrlGenerator={downloadUrlGenerator}
                                sequenceFilter={downloadFilter}
                                referenceGenomesInfo={referenceGenomesInfo}
                                allowSubmissionOfConsensusSequences={schema.submissionDataTypes.consensusSequences}
                                dataUseTermsEnabled={dataUseTermsEnabled}
                                dataUseTermsAgreementHTML={dataUseTermsAgreementHTML}
                                schema={schema}
                                richFastaHeaderFields={schema.richFastaHeaderFields}
                                selectedReferenceNames={referenceSelection?.selectedReferences}
                                referenceIdentifierField={schema.referenceIdentifierField}
                            />
                            {isReleasedPage && accessToken !== undefined && groupId !== undefined && (
                                <DownloadSubmittedDataButton
                                    sequenceFilter={downloadFilter}
                                    backendUrl={clientConfig.backendUrl}
                                    accessToken={accessToken}
                                    organism={organism}
                                    groupId={groupId}
                                    totalSequences={totalSequences}
                                    fetchAccessions={fetchAccessions}
                                />
                            )}
                            {linkOuts !== undefined && linkOuts.length > 0 && (
                                <LinkOutMenu
                                    downloadUrlGenerator={downloadUrlGenerator}
                                    sequenceFilter={downloadFilter}
                                    sequenceCount={linkOutSequenceCount}
                                    linkOuts={linkOuts}
                                    dataUseTermsEnabled={dataUseTermsEnabled}
                                    referenceGenomesInfo={referenceGenomesInfo}
                                    referenceSelection={referenceSelection}
                                />
                            )}
                        </div>
                    </div>

                    <Table
                        schema={schema}
                        data={detailsQuery.data?.data ?? initialDetails?.data ?? []}
                        selectedSeqs={selectedSeqs}
                        setSelectedSeqs={setSelectedSeqs}
                        setPreviewedSeqId={(seqId: string | null) => setPreviewedSeqId(seqId)}
                        previewedSeqId={previewedSeqId}
                        orderBy={{
                            field: orderByField,
                            type: orderDirection,
                        }}
                        setOrderByField={setOrderByField}
                        setOrderDirection={setOrderDirection}
                        columnsToShow={columnsToShow}
                    />

                    <div className='mt-4 flex justify-center'>
                        <Pagination
                            count={Math.ceil((totalSequences ?? 0) / pageSize)}
                            page={page}
                            onChange={(newPage) => {
                                setPage(newPage);
                                window.scrollTo({ top: 0 });
                            }}
                        />
                    </div>
                </div>
            </div>
        </div>
    );
};

export const SearchFullUI = withQueryProvider(InnerSearchFullUI);

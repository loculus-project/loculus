import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { type InnerSearchFullUIProps, SearchFullUI } from './SearchFullUI';
import { testConfig, testOrganism, testServer } from '../../../vitest.setup.ts';
import { getLapisUrl } from '../../config';
import type { FieldValues, MetadataFilter, Schema } from '../../types/config.ts';
import type { AggregatedResponse, DetailsResponse, LapisRequest } from '../../types/lapis.ts';
import {
    SINGLE_SEG_MULTI_REF_REFERENCEGENOMES,
    SINGLE_SEG_SINGLE_REF_REFERENCEGENOMES,
} from '../../types/referenceGenomes.spec.ts';
import { type ReferenceGenomesInfo } from '../../types/referencesGenomes.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { ACTIVE_FILTER_BADGE_TEST_ID } from '../common/ActiveFilters.tsx';

global.ResizeObserver = class FakeResizeObserver {
    observe() {}
    disconnect() {}
    unobserve() {}
};

vi.mock('../../config', () => ({
    fetchAutoCompletion: vi.fn().mockResolvedValue([]),
    getLapisUrl: vi.fn().mockReturnValue('http://lapis.dummy.url'),
}));

vi.mock('../../clientLogger.ts', () => ({
    getClientLogger: () => ({
        error: vi.fn(),
    }),
}));

let lapisUrl = '';
let lapisHostCount = 0;

// The search form's own LAPIS calls (autocomplete, reference counts) are mutations; the search results are queries.
const mockUseAggregated = vi.fn();
vi.mock('../../hooks/useLapis.ts', async (importOriginal) => ({
    ...(await importOriginal<typeof import('../../hooks/useLapis.ts')>()),
    useLapisMutation: (): unknown => mockUseAggregated(),
}));

const info = { dataVersion: '1' };
const twoSequences: DetailsResponse = {
    data: [
        { accession: 'LOC_123456', field1: '2022-01-01', field3: 'Lineage 1' },
        { accession: 'LOC_789012', field1: '2022-01-02', field3: 'Lineage 2' },
    ],
    info,
};

let aggregatedRequests: LapisRequest[] = [];
let detailsRequests: LapisRequest[] = [];
let countResponse = 2;

function mockLapisSearch() {
    // A fresh LAPIS host per test: a request still in flight from an earlier test's component (a retry, say)
    // then goes to that test's host and isn't counted here.
    lapisUrl = `http://lapis-${++lapisHostCount}.dummy.url`;
    vi.mocked(getLapisUrl).mockReturnValue(lapisUrl);
    aggregatedRequests = [];
    detailsRequests = [];
    countResponse = 2;
    testServer.use(
        http.post(`${lapisUrl}/sample/aggregated`, async ({ request }) => {
            aggregatedRequests.push((await request.json()) as LapisRequest);
            return Response.json({ data: [{ count: countResponse }], info } satisfies AggregatedResponse);
        }),
        http.post(`${lapisUrl}/sample/details`, async ({ request }) => {
            detailsRequests.push((await request.json()) as LapisRequest);
            return Response.json(twoSequences);
        }),
    );
}

const defaultSearchFormFilters: MetadataFilter[] = [
    {
        name: 'field1',
        type: 'string',
        autocomplete: false,
        displayName: 'Field 1',
        initiallyVisible: true,
    },
    {
        name: 'field3',
        type: 'string',
        displayName: 'Field 3',
        autocomplete: true,
        initiallyVisible: true,
    },
    {
        name: 'field4',
        type: 'string',
        autocomplete: false,
        displayName: 'Field 4',
        notSearchable: true,
    },
];

function renderSearchFullUI({
    searchFormFilters = [...defaultSearchFormFilters],
    clientConfig = testConfig.public,
    referenceGenomesInfo = SINGLE_SEG_SINGLE_REF_REFERENCEGENOMES,
    hiddenFieldValues = {},
    referenceIdentifierField,
    initialDetails,
    initialAggregated,
}: {
    searchFormFilters?: MetadataFilter[];
    clientConfig?: ClientConfig;
    referenceGenomesInfo?: ReferenceGenomesInfo;
    hiddenFieldValues?: FieldValues;
    referenceIdentifierField?: string | undefined;
    initialDetails?: DetailsResponse;
    initialAggregated?: AggregatedResponse;
} = {}) {
    const metadataSchema: MetadataFilter[] = searchFormFilters.map((filter) => ({
        ...filter,
        grouped: false,
    }));

    const props = {
        accessToken: 'dummyAccessToken',
        referenceGenomesInfo,
        myGroups: [],
        organism: testOrganism,
        clientConfig,
        schema: {
            metadata: metadataSchema,
            tableColumns: ['field1', 'field3'],
            primaryKey: 'accession',
            defaultOrderBy: 'field1',
            defaultOrder: 'ascending',
            submissionDataTypes: {
                consensusSequences: true,
            },
            referenceIdentifierField,
        } as Schema,
        initialDetails,
        initialAggregated,
        initialQueryDict: {},
        hiddenFieldValues,
        isReleasedPage: true,
    } satisfies InnerSearchFullUIProps;

    render(
        <QueryClientProvider client={new QueryClient()}>
            <SearchFullUI {...props} />
        </QueryClientProvider>,
    );
}

describe('SearchFullUI', () => {
    beforeEach(() => {
        Object.defineProperty(window, 'location', {
            value: {
                href: '',
            },
        });
        window.history.replaceState({ path: '' }, '', '');

        mockUseAggregated.mockReturnValue({
            data: undefined,
            isPending: false,
            error: null,
            isError: false,
            mutate: vi.fn(),
        });
        mockLapisSearch();
    });

    it('renders without crashing', async () => {
        renderSearchFullUI();
        expect(await screen.findByText(/Search returned 2 sequences/i)).toBeInTheDocument();
    });

    it('displays sequences data correctly', async () => {
        renderSearchFullUI();

        await waitFor(() => {
            expect(screen.getByText('LOC_123456')).toBeInTheDocument();
            expect(screen.getByText('2022-01-01')).toBeInTheDocument();
            expect(screen.getByText('LOC_789012')).toBeInTheDocument();
            expect(screen.getByText('2022-01-02')).toBeInTheDocument();
        });
    });

    it.each(['5', '-1', 'abc'])('moves invalid page %s to the first page', async (pageParam) => {
        // 250 with page size 100 gives 3 pages, so 5 is past last
        countResponse = 250;

        Object.defineProperty(window, 'location', { value: { href: '', search: `?page=${pageParam}` } });
        renderSearchFullUI();

        await waitFor(() => {
            expect(detailsRequests.at(-1)).toEqual(expect.objectContaining({ offset: 0 }));
        });
    });

    describe('with the results the server rendered', () => {
        const serverRendered = {
            initialDetails: twoSequences,
            initialAggregated: { data: [{ count: 2 }], info },
        };

        it('shows them without requesting them again', async () => {
            renderSearchFullUI(serverRendered);

            expect(screen.getByText(/Search returned 2 sequences/i)).toBeInTheDocument();
            expect(screen.getByText('LOC_123456')).toBeInTheDocument();
            // give any request a chance to go out
            await new Promise((resolve) => setTimeout(resolve, 50));
            expect(aggregatedRequests).toHaveLength(0);
            expect(detailsRequests).toHaveLength(0);
        });

        it('requests results when a filter changes, and serves an earlier filter from the cache', async () => {
            renderSearchFullUI(serverRendered);

            const field1Input = await screen.findByLabelText('Field 1');
            await userEvent.type(field1Input, 'x');

            await waitFor(() => {
                expect(aggregatedRequests).toEqual([expect.objectContaining({ field1: 'x' })]);
                expect(detailsRequests).toEqual([expect.objectContaining({ field1: 'x' })]);
            });
            await waitFor(() => expect(screen.getByText(/Search returned 2 sequences/i)).toBeInTheDocument());

            await userEvent.clear(field1Input);
            await waitFor(() => expect(window.history.state.path).not.toContain('field1='));
            await new Promise((resolve) => setTimeout(resolve, 50));

            expect(aggregatedRequests).toHaveLength(1);
            expect(detailsRequests).toHaveLength(1);
            expect(screen.getByText('LOC_123456')).toBeInTheDocument();
        });

        it('requests the table again when the server fetched other columns', async () => {
            renderSearchFullUI(serverRendered);

            const customizeButton = await screen.findByRole('button', { name: 'Customize columns' });
            await userEvent.click(customizeButton);
            await userEvent.click(await screen.findByRole('checkbox', { name: 'Field 4' }));

            await waitFor(() => {
                expect(detailsRequests).toEqual([
                    expect.objectContaining({ fields: ['field1', 'field3', 'field4', 'accession'] }),
                ]);
            });
            // the count does not depend on the columns
            expect(aggregatedRequests).toHaveLength(0);
        });
    });

    it('should render the form with all fields that are searchable', () => {
        renderSearchFullUI();

        expect(screen.getByLabelText('Accession')).toBeInTheDocument();
        expect(screen.getByLabelText('Field 1')).toBeInTheDocument();
        expect(screen.getByLabelText('Field 3')).toBeInTheDocument();
    });

    it('should not render the form with fields with flag notSearchable', () => {
        renderSearchFullUI({
            searchFormFilters: [
                {
                    name: 'NotSearchable',
                    displayName: 'Not searchable',
                    type: 'string',
                    autocomplete: false,
                    notSearchable: true,
                    initiallyVisible: true,
                },
            ],
        });

        expect(screen.getByLabelText('Accession')).toBeInTheDocument();
        expect(screen.queryByLabelText('Not searchable')).not.toBeInTheDocument();
    });

    it('should not render fields with flag notSearchable in the field selector modal', async () => {
        renderSearchFullUI({
            searchFormFilters: [
                {
                    name: 'NotSearchable',
                    displayName: 'Not searchable',
                    type: 'string',
                    autocomplete: false,
                    notSearchable: true,
                    initiallyVisible: false,
                },
            ],
        });

        const customizeButton = await screen.findByRole('button', { name: 'Add search fields' });
        await userEvent.click(customizeButton);
        expect(screen.queryByLabelText('Not searchable')).not.toBeInTheDocument();
    });

    it('should display timestamp field', () => {
        const timestampFieldName = 'timestampField';
        renderSearchFullUI({
            searchFormFilters: [
                {
                    name: timestampFieldName,
                    type: 'timestamp',
                    displayName: 'Timestamp field',
                    initiallyVisible: true,
                },
            ],
        });

        const timestampField = screen.getByLabelText('Timestamp field');
        expect(timestampField).toBeInTheDocument();
    });

    it('should display date field', () => {
        const dateFieldName = 'dateField';
        renderSearchFullUI({
            searchFormFilters: [
                {
                    name: dateFieldName,
                    type: 'date',
                    initiallyVisible: true,
                    rangeSearch: true,
                    displayName: 'Date field',
                },
            ],
        });

        const dateLabel = screen.getByText('Date field');
        const dateField = dateLabel.nextElementSibling?.getElementsByTagName('input')[0];
        if (!dateField) {
            throw new Error('Date field not found');
        }
    });

    it('toggle field visibility', async () => {
        renderSearchFullUI({});
        expect(await screen.findByLabelText('Field 1')).toBeVisible();
        const customizeButton = await screen.findByRole('button', { name: 'Add search fields' });
        await userEvent.click(customizeButton);
        const field1Checkbox = await screen.findByRole('checkbox', { name: 'Field 1' });
        expect(field1Checkbox).toBeChecked();
        await userEvent.click(field1Checkbox);
        const closeButton = await screen.findByTestId('field-selector-close-button');
        await userEvent.click(closeButton);

        expect(screen.queryByLabelText('Field 1')).not.toBeInTheDocument();
    });

    it('does not store default invisible search field visibilities in URL when set to false as this is unneeded', async () => {
        renderSearchFullUI({
            searchFormFilters: [
                ...defaultSearchFormFilters,
                {
                    name: 'field2',
                    type: 'string',
                    displayName: 'Field 2',
                    autocomplete: false,
                    initiallyVisible: false,
                },
            ],
        });
        const customizeButton = await screen.findByRole('button', { name: 'Add search fields' });
        await userEvent.click(customizeButton);
        const selectNoneButton = await screen.findByRole('button', { name: 'Select none' });
        await userEvent.click(selectNoneButton);
        const closeButton = await screen.findByTestId('field-selector-close-button');
        await userEvent.click(closeButton);
        await waitFor(() => {
            expect(window.history.state.path).toContain('visibility_field1=false');
            expect(window.history.state.path).not.toContain('visibility_field2=false');
        });
    });

    it('does not add hidden field values to the URL when selecting none', async () => {
        renderSearchFullUI({
            searchFormFilters: [
                ...defaultSearchFormFilters,
                {
                    name: 'isRevocation',
                    type: 'string',
                    displayName: 'isRevocation',
                    autocomplete: false,
                    initiallyVisible: false,
                },
                {
                    name: 'versionStatus',
                    type: 'string',
                    displayName: 'versionStatus',
                    autocomplete: false,
                    initiallyVisible: false,
                },
            ],
            hiddenFieldValues: {
                isRevocation: 'false',
                versionStatus: 'LATEST_VERSION',
            },
        });
        const customizeButton = await screen.findByRole('button', { name: 'Add search fields' });
        await userEvent.click(customizeButton);
        const selectNoneButton = await screen.findByRole('button', { name: 'Select none' });
        await userEvent.click(selectNoneButton);
        const closeButton = await screen.findByTestId('field-selector-close-button');
        await userEvent.click(closeButton);
        await waitFor(() => {
            expect(window.history.state.path).not.toContain('isRevocation=');
            expect(window.history.state.path).not.toContain('versionStatus=');
        });
    });

    it('should update the URL with query parameters when a search is performed', async () => {
        renderSearchFullUI();

        const field1Input = await screen.findByLabelText('Field 1');
        await userEvent.type(field1Input, 'abc');

        await waitFor(() => {
            expect(window.history.state.path).toContain('?field1=abc');
        });
    });

    it('toggle column visibility', async () => {
        renderSearchFullUI({});
        // expect we can't see field 4
        expect(screen.queryByRole('columnheader', { name: 'Field 4' })).not.toBeInTheDocument();
        const customizeButton = await screen.findByRole('button', { name: 'Customize columns' });
        await userEvent.click(customizeButton);
        const field4Checkbox = await screen.findByRole('checkbox', { name: 'Field 4' });
        expect(field4Checkbox).not.toBeChecked();
        await userEvent.click(field4Checkbox);
        expect(field4Checkbox).toBeChecked();
        const closeButton = await screen.findByTestId('field-selector-close-button');
        await userEvent.click(closeButton);
        expect(screen.getByRole('columnheader', { name: 'Field 4' })).toBeVisible();
    });

    it('does not store default invisible column visibilities when selecting none', async () => {
        renderSearchFullUI({});
        const customizeButton = await screen.findByRole('button', { name: 'Customize columns' });
        await userEvent.click(customizeButton);
        const selectNoneButton = await screen.findByRole('button', { name: 'Select none' });
        await userEvent.click(selectNoneButton);
        const closeButton = await screen.findByTestId('field-selector-close-button');
        await userEvent.click(closeButton);
        await waitFor(() => {
            expect(window.history.state.path).toContain('column_field1=false');
            expect(window.history.state.path).not.toContain('column_field4=false');
        });
    });

    it('should reset reference specific search fields when changing the selected reference', async () => {
        mockUseAggregated.mockReturnValue({
            data: {
                info,
                data: [
                    { reference: 'ref1', count: 100 },
                    { reference: 'ref2', count: 200 },
                ],
            },
            isPending: false,
            error: null,
            isError: false,
            mutate: vi.fn(),
        });

        renderSearchFullUI({
            referenceIdentifierField: 'reference',
            searchFormFilters: [
                {
                    name: 'field1',
                    type: 'string',
                    displayName: 'Field 1',
                    onlyForReference: 'ref1',
                    initiallyVisible: true,
                },
                {
                    name: 'reference',
                    type: 'string',
                    displayName: 'Reference',
                },
            ],
            referenceGenomesInfo: SINGLE_SEG_MULTI_REF_REFERENCEGENOMES,
        });

        const referenceInput = () => screen.findByLabelText('Reference');
        const mutationsField = () => screen.findByLabelText('Mutations');
        const field1 = () => screen.findByLabelText('Field 1');

        async function selectReference(refName: string) {
            const input = await referenceInput();
            await userEvent.click(input);
            const options = await screen.findAllByRole('option');
            const option = options.find((opt) => opt.textContent.includes(refName));
            await userEvent.click(option!);
        }

        // select reference1 and set mutations and field1
        expect(await referenceInput()).toBeVisible();
        await selectReference('ref1');

        expect(await mutationsField()).toBeVisible();
        await userEvent.type(await mutationsField(), '123{enter}');

        expect(await field1()).toBeVisible();
        await userEvent.type(await field1(), 'test{enter}');

        await assertActiveFilterBadgesAre([
            { fieldLabel: 'Reference', value: 'ref1' },
            { fieldLabel: 'Field 1', value: 'test' },
            { fieldLabel: 'mutation', value: '123' },
        ]);

        // change to reference2 and expect field1 and mutations to be cleared
        await selectReference('ref2');
        await assertActiveFilterBadgesAre([{ fieldLabel: 'Reference', value: 'ref2' }]);

        // set mutations again for reference2
        expect(await mutationsField()).toBeVisible();
        await userEvent.type(await mutationsField(), '234{enter}');
        await assertActiveFilterBadgesAre([
            { fieldLabel: 'Reference', value: 'ref2' },
            { fieldLabel: 'mutation', value: '234' },
        ]);

        // clear reference in reference selector and expect mutations to be cleared
        await userEvent.click(screen.getByLabelText('Clear Reference'));
        expect(screen.queryByTestId(ACTIVE_FILTER_BADGE_TEST_ID)).not.toBeInTheDocument();

        // set reference1 again and set mutations again
        await selectReference('ref1');
        expect(await mutationsField()).toBeVisible();
        await userEvent.type(await mutationsField(), '345{enter}');
        await assertActiveFilterBadgesAre([
            { fieldLabel: 'Reference', value: 'ref1' },
            { fieldLabel: 'mutation', value: '345' },
        ]);

        // remove reference via its filter badge and expect mutations to be cleared
        const badges = await screen.findAllByTestId(ACTIVE_FILTER_BADGE_TEST_ID);
        const referenceBadge = badges.find((badge) => {
            return within(badge).queryByText(`Reference:`) !== null;
        });
        await userEvent.click(await within(referenceBadge!).findByRole('button', { name: 'remove filter' }));
        expect(screen.queryByTestId(ACTIVE_FILTER_BADGE_TEST_ID)).not.toBeInTheDocument();
    });

    async function assertActiveFilterBadgesAre(expected: { fieldLabel: string; value: string }[]) {
        const badges = await screen.findAllByTestId(ACTIVE_FILTER_BADGE_TEST_ID);
        expect(badges, 'number of badges').toHaveLength(expected.length);
        for (const { fieldLabel, value } of expected) {
            assertHasActiveFilterBadge(badges, fieldLabel, value);
        }
    }

    function assertHasActiveFilterBadge(badges: HTMLElement[], fieldLabel: string, value: string) {
        const matchingBadge = badges.find((badge) => {
            return within(badge).queryByText(`${fieldLabel}:`) !== null && within(badge).queryByText(value) !== null;
        });
        expect(matchingBadge, `failed to find badge with label ${fieldLabel} and value ${value}`).toBeDefined();
    }
});

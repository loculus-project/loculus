import { useQuery } from '@tanstack/react-query';
import { Zodios } from '@zodios/core';
import { type FC, useMemo, useState } from 'react';

import { IssueGroupRow } from './IssueGroupRow.tsx';
import { groupProcessingIssues, type IssueGroup } from './groupProcessingIssues.ts';
import { backendApi } from '../../services/backendApi.ts';
import {
    errorsProcessingResult,
    processedStatus,
    type SequenceEntryStatus,
    warningsProcessingResult,
} from '../../types/backend.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { createAuthorizationHeader } from '../../utils/createAuthorizationHeader.ts';
import { Button } from '../common/Button';

const REVIEW_DATA_PAGE_SIZE = 100;
/** Upper bound on entries loaded for the summary; beyond this the summary says it is partial. */
export const MAX_SUMMARY_ENTRIES = 5000;

/** Loads review data of all processed entries with errors or warnings of one group, 100 per request. */
export function useEntriesWithIssues(
    clientConfig: ClientConfig,
    organism: string,
    groupId: number,
    accessToken: string,
    expectedCount: number,
    refreshKey: string,
) {
    return useQuery({
        queryKey: ['review-entries-with-issues', clientConfig.backendUrl, accessToken, organism, groupId, refreshKey],
        enabled: expectedCount > 0,
        // eslint-disable-next-line @typescript-eslint/no-deprecated -- Required in TanStack Query v4; migrate to placeholderData when upgrading to v5.
        keepPreviousData: true,
        queryFn: async () => {
            const api = new Zodios(clientConfig.backendUrl, backendApi);
            const entries: SequenceEntryStatus[] = [];
            for (let page = 0; entries.length < MAX_SUMMARY_ENTRIES; page++) {
                const response = await api.getReviewData({
                    headers: createAuthorizationHeader(accessToken),
                    params: { organism },
                    queries: {
                        groupIdsFilter: groupId.toString(),
                        statusesFilter: processedStatus,
                        processingResultFilter: [errorsProcessingResult, warningsProcessingResult].join(','),
                        page,
                        size: REVIEW_DATA_PAGE_SIZE,
                    },
                });
                entries.push(...response.sequenceEntries);
                if (response.sequenceEntries.length < REVIEW_DATA_PAGE_SIZE) break;
            }
            return entries;
        },
    });
}

type IssueSummaryPanelProps = {
    entries: SequenceEntryStatus[] | undefined;
    isLoading: boolean;
    expectedCount: number;
    metadataDisplayNames: Map<string, string>;
    activeGroupKey: string | undefined;
    onShowGroup: (group: IssueGroup | undefined) => void;
    onFixGroup: (group: IssueGroup) => void;
};

const COLLAPSED_GROUP_COUNT = 8;

export const IssueSummaryPanel: FC<IssueSummaryPanelProps> = ({
    entries,
    isLoading,
    expectedCount,
    metadataDisplayNames,
    activeGroupKey,
    onShowGroup,
    onFixGroup,
}) => {
    const groups = useMemo(() => groupProcessingIssues(entries ?? []), [entries]);
    const [showAll, setShowAll] = useState(false);
    const [expanded, setExpanded] = useState<string | undefined>(undefined);

    if (expectedCount === 0) return null;
    if (entries === undefined) {
        return (
            <div className='text-sm text-gray-600 py-2' data-testid='issue-summary'>
                {isLoading ? 'Summarising errors and warnings…' : null}
            </div>
        );
    }

    const visibleGroups = showAll ? groups : groups.slice(0, COLLAPSED_GROUP_COUNT);
    const displayFields = (fields: string[]) =>
        fields.length === 0 ? 'sequence' : fields.map((field) => metadataDisplayNames.get(field) ?? field).join(', ');

    return (
        <div className='border border-slate-200 rounded-md my-3' data-testid='issue-summary'>
            <div className='px-3 py-2 bg-slate-50 text-sm text-gray-700 flex justify-between'>
                <span>
                    <span className='font-semibold'>{groups.length}</span> distinct issue
                    {groups.length === 1 ? '' : 's'} across <span className='font-semibold'>{entries.length}</span>{' '}
                    sequence{entries.length === 1 ? '' : 's'}
                    {entries.length >= MAX_SUMMARY_ENTRIES && ` (summary limited to the first ${MAX_SUMMARY_ENTRIES})`}
                </span>
                {isLoading && <span className='text-gray-500'>updating…</span>}
            </div>
            <ul className='divide-y divide-slate-100'>
                {visibleGroups.map((group) => (
                    <IssueGroupRow
                        key={group.key}
                        group={group}
                        fieldLabel={displayFields(group.fields)}
                        isActive={group.key === activeGroupKey}
                        entryNoun='sequence'
                        entryLabel={(entry) => `${entry.submissionId} (${entry.accession}.${entry.version})`}
                        isExpanded={group.key === expanded}
                        toggleExpanded={() => setExpanded(group.key === expanded ? undefined : group.key)}
                        onShow={() => onShowGroup(group.key === activeGroupKey ? undefined : group)}
                        onFix={group.fields.length > 0 ? () => onFixGroup(group) : undefined}
                    />
                ))}
            </ul>
            {groups.length > COLLAPSED_GROUP_COUNT && (
                <Button
                    className='px-3 py-2 text-sm text-primary-600 hover:underline'
                    onClick={() => setShowAll(!showAll)}
                >
                    {showAll ? 'Show fewer' : `Show all ${groups.length} issues`}
                </Button>
            )}
        </div>
    );
};

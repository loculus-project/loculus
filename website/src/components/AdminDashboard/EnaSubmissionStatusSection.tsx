import { useQuery } from '@tanstack/react-query';
import { type FC, useState } from 'react';

import { routes } from '../../routes/routes';
import { getErrorMessage } from '../../services/apiRequest';
import { getEnaSubmissions } from '../../services/enaDepositionApi';
import { ENA_SUBMISSIONS_PAGE_SIZE } from '../../settings';
import type { EnaSubmissionStatuses } from '../../types/backend';
import { Checkbox } from '../common/Checkbox';
import ErrorBox from '../common/ErrorBox';
import { Pagination } from '../common/Pagination';
import { Spinner } from '../common/Spinner';
import { withQueryProvider } from '../common/withQueryProvider';

const REFETCH_INTERVAL_MS = 30_000;

const StepCell: FC<{ step: EnaSubmissionStatuses['submissions'][number]['project'] }> = ({ step }) => (
    <td className='border px-2 py-1 align-top'>
        {step?.status ?? '-'}
        {step?.errors?.map((error) => (
            <p key={error} className='text-sm text-red-700 max-w-md break-words'>
                {error}
            </p>
        ))}
    </td>
);

const InnerEnaSubmissionStatusSection: FC = () => {
    const [pageOneIndexed, setPageOneIndexed] = useState(1);
    const [onlyErrors, setOnlyErrors] = useState(false);

    const params = { page: pageOneIndexed - 1, onlyErrors: onlyErrors ? ('true' as const) : ('false' as const) };
    const { data, error, isLoading } = useQuery({
        queryKey: ['enaSubmissions', params],
        queryFn: () => getEnaSubmissions(params),
        refetchInterval: REFETCH_INTERVAL_MS,
    });

    return (
        <>
            <label className='flex items-center gap-2'>
                <Checkbox
                    size='sm'
                    checked={onlyErrors}
                    onChange={(event) => {
                        setOnlyErrors(event.target.checked);
                        setPageOneIndexed(1);
                    }}
                />
                Only show submissions with errors
            </label>
            {isLoading && <Spinner />}
            {error !== null && <ErrorBox>Failed to load ENA submissions: {getErrorMessage(error)}</ErrorBox>}
            {data !== undefined && (
                <>
                    <p className='mt-4'>Total: {data.totalCount}</p>
                    {data.totalCount > 0 && (
                        <div className='overflow-x-auto'>
                            <table className='table-auto border-collapse border border-gray-200 my-4'>
                                <thead>
                                    <tr>
                                        {[
                                            'Accession',
                                            'Organism',
                                            'Group ID',
                                            'Started',
                                            'Overall status',
                                            'Project',
                                            'Sample',
                                            'Raw reads',
                                            'Assembly',
                                        ].map((title) => (
                                            <th key={title} className='border px-2 py-1 text-left'>
                                                {title}
                                            </th>
                                        ))}
                                    </tr>
                                </thead>
                                <tbody>
                                    {data.submissions.map((submission) => {
                                        const accessionVersion = `${submission.accession}.${submission.version}`;
                                        return (
                                            <tr key={accessionVersion}>
                                                <td className='border px-2 py-1 align-top'>
                                                    <a
                                                        className='text-primary-700'
                                                        href={routes.sequenceEntryDetailsPage(accessionVersion)}
                                                    >
                                                        {accessionVersion}
                                                    </a>
                                                </td>
                                                <td className='border px-2 py-1 align-top'>{submission.organism}</td>
                                                <td className='border px-2 py-1 align-top'>{submission.groupId}</td>
                                                <td className='border px-2 py-1 align-top'>
                                                    {submission.startedAt.slice(0, 16).replace('T', ' ')}
                                                </td>
                                                <td className='border px-2 py-1 align-top'>{submission.statusAll}</td>
                                                <StepCell step={submission.project} />
                                                <StepCell step={submission.sample} />
                                                <StepCell step={submission.rawReads} />
                                                <StepCell step={submission.assembly} />
                                            </tr>
                                        );
                                    })}
                                </tbody>
                            </table>
                        </div>
                    )}
                    <Pagination
                        count={Math.ceil(data.totalCount / ENA_SUBMISSIONS_PAGE_SIZE)}
                        page={pageOneIndexed}
                        onChange={setPageOneIndexed}
                    />
                </>
            )}
        </>
    );
};

export const EnaSubmissionStatusSection = withQueryProvider(InnerEnaSubmissionStatusSection);

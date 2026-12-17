import { type FC, useState } from 'react';

import { useBackendQuery } from '../../hooks/useBackend';
import { routes } from '../../routes/routes';
import { getErrorMessage } from '../../services/apiRequest';
import type { ClientConfig } from '../../types/runtimeConfig';
import DisabledUntilHydrated from '../DisabledUntilHydrated';
import ErrorBox from '../common/ErrorBox';
import { Pagination } from '../common/Pagination';
import { Spinner } from '../common/Spinner';
import { withQueryProvider } from '../common/withQueryProvider';

const PAGE_SIZE = 20;

interface Props {
    organisms: { key: string; displayName: string }[];
    clientConfig: ClientConfig;
    accessToken: string;
}

const InnerEnaSubmissionCandidatesSection: FC<Props> = ({ organisms, clientConfig, accessToken }) => {
    const [organism, setOrganism] = useState(organisms[0].key);
    const [pageOneIndexed, setPageOneIndexed] = useState(1);

    const { data, error, isLoading } = useBackendQuery({ clientConfig, accessToken }, 'getEnaSubmissionCandidates', {
        organism,
        page: pageOneIndexed - 1,
        size: PAGE_SIZE,
    });

    return (
        <>
            <label>
                Organism:{' '}
                <DisabledUntilHydrated>
                    <select
                        value={organism}
                        onChange={(event) => {
                            setOrganism(event.target.value);
                            setPageOneIndexed(1);
                        }}
                    >
                        {organisms.map(({ key, displayName }) => (
                            <option key={key} value={key}>
                                {displayName}
                            </option>
                        ))}
                    </select>
                </DisabledUntilHydrated>
            </label>
            {isLoading && <Spinner />}
            {error !== null && <ErrorBox>Failed to load ENA submission candidates: {getErrorMessage(error)}</ErrorBox>}
            {data !== undefined && (
                <>
                    <p className='mt-4'>Total: {data.totalCount}</p>
                    {data.totalCount > 0 && (
                        <div className='overflow-x-auto'>
                            <table className='table-auto border-collapse border border-gray-200 my-4'>
                                <thead>
                                    <tr>
                                        <th className='border px-2 py-1 text-left'>Accession</th>
                                        <th className='border px-2 py-1 text-left'>Submission ID</th>
                                        <th className='border px-2 py-1 text-left'>Group</th>
                                        <th className='border px-2 py-1 text-left'>Released</th>
                                        <th className='border px-2 py-1 text-left'>ENA fields set by submitter</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {Object.entries(data.entries).map(
                                        ([accessionVersion, { metadata, hasSubmitterProvidedEnaMetadata }]) => (
                                            <tr key={accessionVersion}>
                                                <td className='border px-2 py-1'>
                                                    <a
                                                        className='text-primary-700'
                                                        href={routes.sequenceEntryDetailsPage(accessionVersion)}
                                                    >
                                                        {accessionVersion}
                                                    </a>
                                                </td>
                                                <td className='border px-2 py-1'>{metadata.submissionId}</td>
                                                <td className='border px-2 py-1'>
                                                    {metadata.groupName} ({metadata.groupId})
                                                </td>
                                                <td className='border px-2 py-1'>{metadata.releasedDate}</td>
                                                <td className='border px-2 py-1'>
                                                    {hasSubmitterProvidedEnaMetadata && 'Yes, please check'}
                                                </td>
                                            </tr>
                                        ),
                                    )}
                                </tbody>
                            </table>
                        </div>
                    )}
                    <Pagination
                        count={Math.ceil(data.totalCount / PAGE_SIZE)}
                        page={pageOneIndexed}
                        onChange={setPageOneIndexed}
                    />
                </>
            )}
        </>
    );
};

export const EnaSubmissionCandidatesSection = withQueryProvider(InnerEnaSubmissionCandidatesSection);

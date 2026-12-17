import { useMutation } from '@tanstack/react-query';
import { type FC, useState } from 'react';
import { toast } from 'react-toastify';

import { useBackendQuery } from '../../hooks/useBackend';
import { routes } from '../../routes/routes';
import { getErrorMessage } from '../../services/apiRequest';
import { submitToEna } from '../../services/enaDepositionApi';
import { ENA_SUBMISSION_CANDIDATES_PAGE_SIZE } from '../../settings';
import type { ClientConfig } from '../../types/runtimeConfig';
import { displayConfirmationDialog } from '../ConfirmationDialog';
import DisabledUntilHydrated from '../DisabledUntilHydrated';
import { Button } from '../common/Button';
import { Checkbox } from '../common/Checkbox';
import ErrorBox from '../common/ErrorBox';
import { Pagination } from '../common/Pagination';
import { Spinner } from '../common/Spinner';
import { withQueryProvider } from '../common/withQueryProvider';

interface Props {
    organisms: { key: string; displayName: string }[];
    clientConfig: ClientConfig;
    accessToken: string;
    submissionEnabled: boolean;
}

const InnerEnaSubmissionCandidatesSection: FC<Props> = ({
    organisms,
    clientConfig,
    accessToken,
    submissionEnabled,
}) => {
    const [organism, setOrganism] = useState(organisms[0].key);
    const [pageOneIndexed, setPageOneIndexed] = useState(1);

    const [selected, setSelected] = useState<string[]>([]);

    const page = pageOneIndexed - 1;
    const { data, error, isLoading, refetch } = useBackendQuery(
        { clientConfig, accessToken },
        'getEnaSubmissionCandidates',
        { organism, page, size: ENA_SUBMISSION_CANDIDATES_PAGE_SIZE },
    );

    const submit = useMutation({
        mutationFn: submitToEna,
        onSuccess: ({ inserted }, { accessionVersions }) => {
            const message = `Added ${inserted.length} of ${accessionVersions.length} sequences to the ENA submission queue.`;
            if (inserted.length === accessionVersions.length) {
                toast.success(`${message} They disappear from this list shortly.`, {
                    position: 'top-center',
                    autoClose: 3000,
                });
            } else {
                toast.warn(`${message} The others are suppressed, already in the queue or no longer on this page.`, {
                    position: 'top-center',
                    autoClose: false,
                });
            }
            setSelected([]);
            void refetch();
        },
        onError: (error) =>
            toast.error(`Failed to submit to ENA: ${getErrorMessage(error)}`, {
                position: 'top-center',
                autoClose: false,
            }),
    });

    const accessionVersionsOnPage = Object.keys(data?.entries ?? {});
    // The list can change when it is refetched, so ignore selected entries that are no longer shown
    const accessionVersions = accessionVersionsOnPage.filter((it) => selected.includes(it));
    const allSelected = accessionVersions.length === accessionVersionsOnPage.length;

    const toggle = (accessionVersion: string) =>
        setSelected((current) =>
            current.includes(accessionVersion)
                ? current.filter((it) => it !== accessionVersion)
                : [...current, accessionVersion],
        );

    const goToPage = (newPage: number) => {
        setPageOneIndexed(newPage);
        setSelected([]);
    };

    return (
        <>
            <label>
                Organism:{' '}
                <DisabledUntilHydrated>
                    <select
                        value={organism}
                        onChange={(event) => {
                            setOrganism(event.target.value);
                            goToPage(1);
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
                                        {submissionEnabled && (
                                            <th className='border px-2 py-1'>
                                                <Checkbox
                                                    size='sm'
                                                    aria-label='Select all on this page'
                                                    checked={allSelected}
                                                    onChange={() =>
                                                        setSelected(allSelected ? [] : accessionVersionsOnPage)
                                                    }
                                                />
                                            </th>
                                        )}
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
                                                {submissionEnabled && (
                                                    <td className='border px-2 py-1'>
                                                        <Checkbox
                                                            size='sm'
                                                            aria-label={`Select ${accessionVersion}`}
                                                            checked={selected.includes(accessionVersion)}
                                                            onChange={() => toggle(accessionVersion)}
                                                        />
                                                    </td>
                                                )}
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
                    {submissionEnabled && data.totalCount > 0 && (
                        <Button
                            variant='primary'
                            className='mb-4'
                            disabled={accessionVersions.length === 0 || submit.isPending}
                            onClick={() =>
                                displayConfirmationDialog({
                                    dialogText: `Are you sure you want to submit ${accessionVersions.length} sequence(s) to ENA?`,
                                    confirmButtonText: 'Submit',
                                    onConfirmation: () => submit.mutate({ organism, page, accessionVersions }),
                                })
                            }
                        >
                            Submit {accessionVersions.length} selected to ENA
                        </Button>
                    )}
                    <Pagination
                        count={Math.ceil(data.totalCount / ENA_SUBMISSION_CANDIDATES_PAGE_SIZE)}
                        page={pageOneIndexed}
                        onChange={goToPage}
                    />
                </>
            )}
        </>
    );
};

export const EnaSubmissionCandidatesSection = withQueryProvider(InnerEnaSubmissionCandidatesSection);

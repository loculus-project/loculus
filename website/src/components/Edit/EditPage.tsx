import { type FC, useMemo, useState } from 'react';
import { toast } from 'react-toastify';

import { EditableSequences } from './EditableSequences.ts';
import { EditableMetadata, getUnknownRows, MetadataForm, SubmissionIdRow, Subtitle } from './MetadataForm.tsx';
import { SequencesForm } from './SequencesForm.tsx';
import { getClientLogger } from '../../clientLogger.ts';
import { useBackendMutation } from '../../hooks/useBackend.ts';
import { routes } from '../../routes/routes.ts';
import { getErrorMessage } from '../../services/apiRequest.ts';
import {
    type FilesByCategory,
    type ProcessingAnnotation,
    type SequenceEntryToEdit,
    approvedForReleaseStatus,
    isAnnotationOfField,
} from '../../types/backend.ts';
import { type FileSharingConfig, type InputField, type SubmissionDataTypes } from '../../types/config.ts';
import {
    getLatestAccessionVersionForRevision,
    isLatestVersionRevocation,
    type SequenceEntryHistory,
} from '../../types/lapis.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';
import { getAccessionVersionString, parseAccessionVersionFromString } from '../../utils/extractAccessionVersion.ts';
import { displayConfirmationDialog } from '../ConfirmationDialog.tsx';
import { Errors, Warnings } from '../ReviewPage/ReviewCard.tsx';
import { SequenceEntryHistoryMenu } from '../SequenceDetailsPage/SequenceEntryHistoryMenu.tsx';
import { ExtraFilesUpload } from '../Submission/DataUploadForm.tsx';
import {
    applyFileMappings,
    getSingleSubmissionFileMapping,
    validateSubmissionFileMapping,
} from '../Submission/FileUpload/fileMapping.ts';
import { RawFile, type ProcessedFile } from '../Submission/FileUpload/fileProcessing.ts';
import {
    deriveFileMapping,
    getPreviousFileUploadStates,
    validateFileUploadStates,
    type FileUploadState,
} from '../Submission/FileUpload/fileUpload.ts';
import { Button } from '../common/Button';
import ErrorBox from '../common/ErrorBox';
import { Spinner } from '../common/Spinner';
import { withQueryProvider } from '../common/withQueryProvider.tsx';

type EditPageProps = {
    organism: string;
    clientConfig: ClientConfig;
    dataToEdit: SequenceEntryToEdit;
    accessToken: string;
    groupedInputFields: Map<string, InputField[]>;
    submissionDataTypes: SubmissionDataTypes;
    fileSharingConfig: FileSharingConfig;
    sequenceEntryHistory?: SequenceEntryHistory;
    metadataDisplayNames?: Map<string, string>;
};

const logger = getClientLogger('EditPage');

const InnerEditPage: FC<EditPageProps> = ({
    organism,
    dataToEdit,
    clientConfig,
    accessToken,
    groupedInputFields,
    submissionDataTypes,
    fileSharingConfig,
    sequenceEntryHistory,
    metadataDisplayNames = new Map(),
}) => {
    const [editableMetadata, setEditableMetadata] = useState(EditableMetadata.fromInitialData(dataToEdit));
    const [editableSequences, setEditableSequences] = useState(
        EditableSequences.fromInitialData(dataToEdit, submissionDataTypes.maxSequencesPerEntry),
    );

    const extraFilesEnabled = submissionDataTypes.files?.enabled ?? false;
    const [fileUploadStates, setFileUploadStates] = useState<Map<string, FileUploadState>>(() =>
        dataToEdit.submittedData.files ? getPreviousFileUploadStates(dataToEdit.submittedData.files) : new Map(),
    );

    const fileMapping = useMemo(() => deriveFileMapping(fileUploadStates), [fileUploadStates]);

    const isCreatingRevision = dataToEdit.status === approvedForReleaseStatus;

    const { mutate: submitRevision, isPending: isRevisionPending } = useSubmitRevision(
        organism,
        clientConfig,
        accessToken,
        dataToEdit,
        (message) => toast.error(message, { position: 'top-center', autoClose: false }),
    );

    const { mutate: submitEdit, isPending: isEditPending } = useSubmitEdit(
        organism,
        clientConfig,
        accessToken,
        dataToEdit,
        (message) => toast.error(message, { position: 'top-center', autoClose: false }),
    );

    const submitEditedDataForAccessionVersion = async () => {
        const missingSequencesError = `Submissions for organism '${organism}' must contain at least one consensus sequence.`;
        if (isCreatingRevision) {
            const fastaIds = submissionDataTypes.consensusSequences ? editableSequences.getFastaIds() : undefined;
            const metadataFile = editableMetadata.getMetadataTsv(
                dataToEdit.submissionId,
                dataToEdit.accession,
                fastaIds,
                submissionDataTypes.files?.categories,
            );
            if (metadataFile === undefined) {
                toast.error('Please enter metadata.', { position: 'top-center', autoClose: false });
                return;
            }

            let mFile: ProcessedFile = new RawFile(metadataFile);

            if (extraFilesEnabled && fileMapping !== undefined) {
                const submissionFileMapping = getSingleSubmissionFileMapping(dataToEdit.submissionId, fileMapping);

                const validation = validateSubmissionFileMapping(submissionFileMapping, fileSharingConfig);
                if (validation.isErr()) {
                    toast.error(validation.error.message, { position: 'top-center', autoClose: false });
                    return;
                }

                const metadataWithFileMapping = await applyFileMappings(mFile, submissionFileMapping);
                if (metadataWithFileMapping.isErr()) {
                    toast.error(metadataWithFileMapping.error.message, { position: 'top-center', autoClose: false });
                    return;
                }
                mFile = metadataWithFileMapping.value;
            }

            if (!submissionDataTypes.consensusSequences) {
                submitRevision({
                    organism,
                    metadataFile: mFile.inner(),
                });
                return;
            }
            if (editableSequences.hasNoSequences()) {
                toast.error(missingSequencesError, {
                    position: 'top-center',
                    autoClose: false,
                });
                return;
            }
            submitRevision({
                organism,
                metadataFile: mFile.inner(),
                sequenceFile: editableSequences.getSequenceFasta(),
            });
        } else {
            let fileMappingForEdit: FilesByCategory | null = null;
            if (extraFilesEnabled && fileMapping !== undefined) {
                const validation = validateSubmissionFileMapping(
                    getSingleSubmissionFileMapping(dataToEdit.submissionId, fileMapping),
                    fileSharingConfig,
                );
                if (validation.isErr()) {
                    toast.error(validation.error.message, { position: 'top-center', autoClose: false });
                    return;
                }

                fileMappingForEdit = Object.fromEntries(
                    [...fileMapping].map(([category, files]) => [
                        category,
                        [...files.entries()].map(([path, fileId]) => ({ fileId, name: path })),
                    ]),
                );
            }
            if (submissionDataTypes.consensusSequences && editableSequences.hasNoSequences()) {
                toast.error(missingSequencesError, {
                    position: 'top-center',
                    autoClose: false,
                });
                return;
            }
            submitEdit({
                organism,
                accession: dataToEdit.accession,
                version: dataToEdit.version,
                data: {
                    metadata: editableMetadata.getMetadataRecord(),
                    unalignedNucleotideSequences: editableSequences.getSequenceRecord(),
                    files: fileMappingForEdit,
                },
            });
        }
    };

    const handleSubmit = () => {
        const fileUploadStateResult = validateFileUploadStates(fileUploadStates);
        if (fileUploadStateResult.isErr()) {
            toast.error(fileUploadStateResult.error.message, { position: 'top-center', autoClose: false });
            return;
        }

        displayConfirmationDialog({
            dialogText: 'Do you really want to submit?',
            onConfirmation: submitEditedDataForAccessionVersion,
        });
    };

    const isPending = isRevisionPending || isEditPending;
    const latestVersionForRevision = sequenceEntryHistory
        ? getLatestAccessionVersionForRevision(sequenceEntryHistory)?.version
        : undefined;
    const revisePageRoute = (accession: string, version: number | undefined) => {
        return routes.revisePage(organism, dataToEdit.groupId, 'form', accession, version?.toString());
    };

    const shownFieldNames = [
        ...Array.from(groupedInputFields.values())
            .flat()
            .filter((field) => !field.noEdit)
            .map((field) => field.name),
        ...getUnknownRows(editableMetadata, groupedInputFields).map((row) => row.key),
    ];
    const isNotShownAtField = (annotation: ProcessingAnnotation) =>
        !shownFieldNames.some((name) => isAnnotationOfField(dataToEdit, annotation, name, 'Metadata'));
    const otherErrors = (dataToEdit.errors ?? []).filter(isNotShownAtField);
    const otherWarnings = (dataToEdit.warnings ?? []).filter(isNotShownAtField);

    return (
        <>
            <div className='flex items-center justify-between mb-4'>
                <h1 className='title'>
                    {isCreatingRevision ? 'Create new revision from' : 'Edit'} {dataToEdit.accession}.
                    {dataToEdit.version}
                </h1>
                {sequenceEntryHistory && sequenceEntryHistory.length > 1 && (
                    <SequenceEntryHistoryMenu
                        sequenceEntryHistory={sequenceEntryHistory}
                        accessionVersion={getAccessionVersionString(dataToEdit)}
                        handleLink={(accessionVersion) => {
                            const { accession, version } = parseAccessionVersionFromString(accessionVersion);
                            return revisePageRoute(accession, version);
                        }}
                    />
                )}
            </div>
            {isCreatingRevision && isLatestVersionRevocation(sequenceEntryHistory) && (
                <ErrorBox title='The latest version of this sequence is a revocation.' level='warning' className='mb-2'>
                    <p className='mt-2'>Revising will create a new version that supersedes the revocation.</p>
                </ErrorBox>
            )}
            {isCreatingRevision &&
                latestVersionForRevision !== undefined &&
                dataToEdit.version < latestVersionForRevision && (
                    <ErrorBox
                        title='This is not the latest version of this sequence entry.'
                        level='warning'
                        className='mb-2'
                    >
                        <div className='space-y-2 mt-2'>
                            <p>By revising from this version, existing changes from later versions will be lost.</p>
                            <p>
                                To revise from the latest version, click{' '}
                                <a href={revisePageRoute(dataToEdit.accession, latestVersionForRevision)}>here</a>.
                            </p>
                        </div>
                    </ErrorBox>
                )}
            {otherErrors.length + otherWarnings.length > 0 && (
                <div className='rounded-lg border border-gray-200 bg-gray-50 p-2'>
                    <h2 className='subtitle mx-2'>Errors and warnings that are not about a single field</h2>
                    {otherErrors.length > 0 && (
                        <Errors
                            errors={otherErrors}
                            accession={dataToEdit.accession}
                            metadataDisplayNames={metadataDisplayNames}
                        />
                    )}
                    {otherWarnings.length > 0 && (
                        <Warnings
                            warnings={otherWarnings}
                            accession={dataToEdit.accession}
                            metadataDisplayNames={metadataDisplayNames}
                        />
                    )}
                </div>
            )}
            <table className='customTable'>
                <tbody className='w-full'>
                    <Subtitle title='Original data' bold />
                    <SubmissionIdRow submissionId={dataToEdit.submissionId} />
                    <MetadataForm
                        editableMetadata={editableMetadata}
                        setEditableMetadata={setEditableMetadata}
                        groupedInputFields={groupedInputFields}
                        dataToEdit={dataToEdit}
                    />
                </tbody>
            </table>
            {submissionDataTypes.consensusSequences && (
                <div className='mt-4 space-y-4'>
                    <SequencesForm
                        editableSequences={editableSequences}
                        setEditableSequences={setEditableSequences}
                        dataToEdit={dataToEdit}
                        isLoading={isPending}
                    />
                </div>
            )}
            {extraFilesEnabled && (
                <div className='mt-4'>
                    <ExtraFilesUpload
                        accessToken={accessToken}
                        clientConfig={clientConfig}
                        inputMode='form'
                        groupId={dataToEdit.groupId}
                        fileCategories={submissionDataTypes.files?.categories ?? []}
                        fileUploadStates={fileUploadStates}
                        setFileUploadStates={setFileUploadStates}
                        onError={(msg) => toast.error(msg, { position: 'top-center', autoClose: false })}
                        fileSharingConfig={fileSharingConfig}
                    />
                </div>
            )}
            <div className={isCreatingRevision ? 'flex justify-end gap-x-6' : 'flex items-center gap-4 mt-4'}>
                <Button variant='primary' onClick={handleSubmit} disabled={isPending}>
                    {isPending && <Spinner size='sm' className='mr-2' />}
                    {isCreatingRevision ? 'Upload and proceed to Approval' : 'Submit edits and proceed to Approval'}
                </Button>
            </div>
        </>
    );
};

export const EditPage = withQueryProvider(InnerEditPage);

function useSubmitRevision(
    organism: string,
    clientConfig: ClientConfig,
    accessToken: string,
    reviewData: SequenceEntryToEdit,
    openErrorFeedback: (message: string) => void,
) {
    return useBackendMutation({ clientConfig, accessToken }, 'revise', {
        onSuccess: async () => {
            await logger.info('Successfully submitted revision for ' + getAccessionVersionString(reviewData));
            location.href = routes.userSequenceReviewPage(organism, reviewData.groupId);
        },
        onError: async (error) => {
            const errorDetail = getErrorMessage(error);
            const message = `Failed to submit revision for ${getAccessionVersionString(reviewData)}: ${errorDetail}`;
            await logger.info(message);
            openErrorFeedback(message);
        },
    });
}

function useSubmitEdit(
    organism: string,
    clientConfig: ClientConfig,
    accessToken: string,
    reviewData: SequenceEntryToEdit,
    openErrorFeedback: (message: string) => void,
) {
    return useBackendMutation({ clientConfig, accessToken }, 'submitEditedData', {
        onSuccess: async () => {
            await logger.info('Successfully submitted edited data ' + getAccessionVersionString(reviewData));
            location.href = routes.userSequenceReviewPage(organism, reviewData.groupId);
        },
        onError: async (error) => {
            const errorDetail = getErrorMessage(error);
            const message = `Failed to submit edited data for ${getAccessionVersionString(reviewData)}: ${errorDetail}`;
            await logger.info(message);
            openErrorFeedback(message);
        },
    });
}

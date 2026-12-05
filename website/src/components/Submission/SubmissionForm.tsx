import { type FC } from 'react';
import { toast } from 'react-toastify';

import { DataUploadForm } from './DataUploadForm.tsx';
import type { ExampleReference } from './ExampleData/generateExampleData.ts';
import type { InputMode } from './FormOrUploadWrapper.tsx';
import type { PreflightField } from './Preflight/preflight.ts';
import { routes } from '../../routes/routes.ts';
import { type Group } from '../../types/backend.ts';
import type { FileSharingConfig, InputField } from '../../types/config.ts';
import type { SubmissionDataTypes } from '../../types/config.ts';
import type { ClientConfig } from '../../types/runtimeConfig.ts';

type SubmissionFormProps = {
    accessToken: string;
    instanceName: string;
    organism: string;
    clientConfig: ClientConfig;
    group: Group;
    inputMode: InputMode;
    metadataTemplateFields: Map<string, InputField[]>;
    preflightFields?: PreflightField[];
    exampleReferences?: ExampleReference[];
    authorsFields: string[];
    submissionDataTypes: SubmissionDataTypes;
    dataUseTermsEnabled: boolean;
    fileSharingConfig: FileSharingConfig;
};

export const SubmissionForm: FC<SubmissionFormProps> = ({
    accessToken,
    instanceName,
    organism,
    clientConfig,
    group,
    inputMode,
    metadataTemplateFields,
    preflightFields,
    exampleReferences,
    authorsFields,
    submissionDataTypes,
    dataUseTermsEnabled,
    fileSharingConfig,
}) => {
    return (
        <div className='flex flex-col items-center'>
            <DataUploadForm
                accessToken={accessToken}
                instanceName={instanceName}
                organism={organism}
                metadataTemplateFields={metadataTemplateFields}
                preflightFields={preflightFields}
                exampleReferences={exampleReferences}
                authorsFields={authorsFields}
                clientConfig={clientConfig}
                action='submit'
                inputMode={inputMode}
                onError={(message) => toast.error(message, { position: 'top-center', autoClose: false })}
                group={group}
                onSuccess={() => {
                    window.location.href = routes.userSequenceReviewPage(organism, group.groupId);
                }}
                submissionDataTypes={submissionDataTypes}
                dataUseTermsEnabled={dataUseTermsEnabled}
                fileSharingConfig={fileSharingConfig}
            />
        </div>
    );
};

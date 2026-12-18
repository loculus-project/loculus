import type { FC } from 'react';

import { getInsdcGroupFields } from './insdcGroupFields';
import { routes } from '../../routes/routes';
import type { Group, NewGroup } from '../../types/backend';
import type { ConfirmationWizardStep } from '../common/ConfirmationWizard';

const ExistingGroupsTable: FC<{ existingGroups: Group[] }> = ({ existingGroups }) => (
    <div className='mt-4 overflow-x-auto max-h-[150px]'>
        <table className='w-full text-sm border border-gray-200'>
            <thead className='bg-gray-50 text-left'>
                <tr>
                    <th className='px-2 py-1 font-medium'>Group name</th>
                    <th className='px-2 py-1 font-medium'>Institute</th>
                    <th className='px-2 py-1 font-medium'>Email</th>
                </tr>
            </thead>
            <tbody>
                {existingGroups.map((group) => (
                    <tr key={group.groupId} className='border-t border-gray-200'>
                        <td className='px-2 py-1'>{group.groupName}</td>
                        <td className='px-2 py-1'>{group.institution}</td>
                        <td className='px-2 py-1'>{group.contactEmail}</td>
                    </tr>
                ))}
            </tbody>
        </table>
    </div>
);

export const existingGroupNameStep = (group: NewGroup, existingGroups: Group[]): ConfirmationWizardStep => ({
    id: 'existingGroupName',
    content: (
        <>
            <h3 className='font-bold text-lg pr-8'>Group name already in use!</h3>
            <p className='text-sm text-gray-800 mt-2'>
                One or more groups with the name <span className='font-semibold'>"{group.groupName}"</span> already
                exist. Please choose another group name or make a request to join an existing group using the contact
                information provided in the table below.
            </p>
            <p className='text-sm text-gray-800 mt-2'>
                Alternatively, you may proceed with an additional group called{' '}
                <span className='font-semibold'>"{group.groupName}"</span>, though this is not recommended.
            </p>
            <ExistingGroupsTable existingGroups={existingGroups} />
        </>
    ),
    confirmButtonText: `Use the name "${group.groupName}" anyway`,
    closeButtonText: 'Choose another name',
});

const InsdcPreviewRow: FC<{ externalField: string; preview: string }> = ({ externalField, preview }) => (
    <tr className='border-t border-gray-200 align-top'>
        <td className='px-2 py-1 font-medium'>{externalField}</td>
        <td className='px-2 py-1 break-words'>{preview}</td>
    </tr>
);

export const insdcPreviewStep = ({
    group,
    isEdit,
    confirmButtonText,
    instanceName,
}: {
    group: NewGroup;
    isEdit: boolean;
    confirmButtonText: string;
    instanceName: string;
}): ConfirmationWizardStep => {
    const fields = getInsdcGroupFields(group);
    return {
        id: 'insdcPreview',
        content: (
            <>
                <h3 className='font-bold text-lg pr-8'>Check how your group will appear in INSDC</h3>
                <p className='text-sm text-gray-800 mt-2'>
                    Sequences submitted by this group under{' '}
                    <a href={routes.datauseTermsPage()} target='_blank' className='underline'>
                        OPEN data use terms
                    </a>{' '}
                    are deposited with the INSDC. Information entered during group creation affects how your sequences
                    will appear there. Please review the information below carefully, as this information on INSDC
                    records will not be updated after they've been created.
                </p>
                <table className='mt-4 w-full table-fixed text-sm border border-gray-200'>
                    <colgroup>
                        <col className='w-56' />
                        <col />
                    </colgroup>
                    <thead className='bg-gray-50 text-left'>
                        <tr>
                            <th className='px-2 py-1 font-medium'>Where it appears</th>
                            <th className='px-2 py-1 font-medium'>What it will say</th>
                        </tr>
                    </thead>
                    <tbody>
                        <InsdcPreviewRow externalField='BioProject title*' preview={fields.bioProjectTitle} />
                        <InsdcPreviewRow
                            externalField='Center name of BioProjects and BioSamples'
                            preview={fields.centerName}
                        />
                        <InsdcPreviewRow
                            externalField='Submitter address on each sequence record'
                            preview={fields.assemblyAddress}
                        />
                    </tbody>
                </table>
                <p className='text-xs text-gray-600 mt-1'>
                    *We will create one BioProject for each organism this group submits sequences for. In the BioProject
                    title, <code>&lt;organism&gt;</code> will be replaced with the organism's scientific name, e.g.,{' '}
                    <em>Monkeypox virus</em>.
                </p>
                {isEdit && (
                    <p className='text-sm text-gray-800 mt-4'>
                        <strong>
                            Editing group information on {instanceName} won't update existing INSDC records.
                        </strong>{' '}
                        Furthermore, updating group information on {instanceName} after you've already submitted
                        sequences through the group may lead to inconsistent annotations on future INSDC records. You
                        may consider{' '}
                        <a href={routes.createGroup()} target='_blank' className='underline'>
                            creating a new group
                        </a>{' '}
                        instead to avoid this.
                    </p>
                )}
            </>
        ),
        confirmButtonText,
        closeButtonText: 'Go back and edit',
    };
};

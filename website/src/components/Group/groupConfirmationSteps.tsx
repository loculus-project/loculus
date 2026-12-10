import type { FC } from 'react';

import { getInsdcGroupFields } from './insdcGroupFields';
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

const InsdcPreviewRow: FC<{ record: string; field: string; value: string }> = ({ record, field, value }) => (
    <tr className='border-t border-gray-200 align-top'>
        <td className='px-2 py-1 font-medium whitespace-nowrap'>{record}</td>
        <td className='px-2 py-1 whitespace-nowrap'>{field}</td>
        <td className='px-2 py-1 break-words'>{value}</td>
    </tr>
);

export const insdcPreviewStep = ({
    group,
    isEdit,
    confirmButtonText,
}: {
    group: NewGroup;
    isEdit: boolean;
    confirmButtonText: string;
}): ConfirmationWizardStep => {
    const fields = getInsdcGroupFields(group);
    return {
        id: 'insdcPreview',
        content: (
            <>
                <h3 className='font-bold text-lg pr-8'>How your group appears in INSDC</h3>
                <p className='text-sm text-gray-800 mt-2'>
                    When your group's sequences are deposited to INSDC (ENA, NCBI and DDBJ), the group name,
                    institution, and address are used in the public records created for them. Please check that they
                    look right.
                </p>
                <table className='mt-4 w-full table-fixed text-sm border border-gray-200'>
                    <colgroup>
                        <col className='w-24' />
                        <col className='w-36' />
                        <col />
                    </colgroup>
                    <thead className='bg-gray-50 text-left'>
                        <tr>
                            <th className='px-2 py-1 font-medium'>Record</th>
                            <th className='px-2 py-1 font-medium'>Field</th>
                            <th className='px-2 py-1 font-medium'>Value</th>
                        </tr>
                    </thead>
                    <tbody>
                        <InsdcPreviewRow record='BioProject' field='Title' value={fields.bioProjectTitle} />
                        <InsdcPreviewRow record='BioSample' field='Center name' value={fields.centerName} />
                        <InsdcPreviewRow record='Assembly' field='Submitter address' value={fields.assemblyAddress} />
                    </tbody>
                </table>
                <p className='text-xs text-gray-600 mt-1'>
                    Your group gets a separate BioProject for each organism it submits. <code>&lt;organism&gt;</code>{' '}
                    stands for that organism's scientific name.
                </p>
                {isEdit && (
                    <p className='text-sm text-gray-800 mt-4'>
                        <strong>Changes don't update records already in INSDC.</strong> A BioProject is created once per
                        group and organism. For organisms this group has already deposited, new records keep the group
                        name and institution of the existing BioProject; only the city, state and country in new
                        assembly addresses are updated.
                    </p>
                )}
            </>
        ),
        confirmButtonText,
        closeButtonText: 'Go back and edit',
    };
};

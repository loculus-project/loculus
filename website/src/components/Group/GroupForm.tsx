import { useState, type FC, type FormEvent } from 'react';

import { ExistingGroupsModal } from './ExistingGroupsModal.tsx';
import {
    AddressLineOneInput,
    AddressLineTwoInput,
    CityInput,
    CountryInput,
    CountryInputNoOptionChosen,
    EmailContactInput,
    GroupNameInput,
    InstitutionNameInput,
    PostalCodeInput,
    StateInput,
    groupFromFormData,
} from './Inputs';
import { getClientLogger } from '../../clientLogger.ts';
import { getErrorMessage } from '../../services/apiRequest.ts';
import { type Group, type NewGroup } from '../../types/backend';
import { ErrorFeedback } from '../ErrorFeedback.tsx';
import { Button } from '../common/Button';

const logger = getClientLogger('GroupForm');

const PLACEHOLDER_NEWGROUP: NewGroup = {
    groupName: '',
    institution: '',
    address: {
        line1: '',
        city: '',
        postalCode: '',
        country: '',
    },
    contactEmail: '',
};

interface GroupFormProps {
    /**
     * The title above the form fields.
     */
    title: string;
    /**
     * The text on the button at the bottom of the field (i.e. "create" or "update").
     */
    buttonText: string;
    /**
     * The default values to fill into the fields of the form.
     */
    defaultGroupData?: NewGroup;
    /**
     * Provide this when editing existing group to prevent 'existing group alert'
     * for the group that's currently being edited
     */
    editingGroupId?: number;
    /**
     * A handler to call when the button is clicked (i.e. create or update a group).
     * @param group The new group information entered into the form.
     * @returns The URL of the page to go to after submitting. Throws on failure.
     */
    onSubmit: (group: NewGroup) => Promise<string>;
    /**
     * Handler that can be used to check if the name of the group being created is
     * already in use by another group in the database.
     * @param groupName Group name to filter the results by
     * @returns The existing groups with that name. Throws on failure.
     */
    getGroups: (groupName: string) => Promise<Group[]>;
}

export const GroupForm: FC<GroupFormProps> = ({
    title,
    buttonText,
    defaultGroupData,
    editingGroupId,
    onSubmit,
    getGroups,
}) => {
    const [currentGroup, setCurrentGroup] = useState(PLACEHOLDER_NEWGROUP);
    const [existingGroups, setExistingGroups] = useState<Group[]>([]);
    const [isExistingGroupModalOpen, setIsExistingGroupModalOpen] = useState(false);
    const [isSubmitting, setIsSubmitting] = useState(false);
    const [errorMessage, setErrorMessage] = useState<string | undefined>(undefined);

    const submitGroup = async (group: NewGroup): Promise<void> => {
        if (isSubmitting) return;

        setIsSubmitting(true);
        try {
            window.location.href = await onSubmit(group);
        } catch (error) {
            const action = editingGroupId === undefined ? 'create' : 'edit';
            const message = `Failed to ${action} group: ${getErrorMessage(error)}`;
            const groupIdInfo = editingGroupId === undefined ? '' : ` (groupId ${editingGroupId})`;
            void logger.error(`${message}${groupIdInfo}`);
            setErrorMessage(message);
        } finally {
            setIsSubmitting(false);
        }
    };

    const submitFromForm = async (e: FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        const formData = new FormData(e.currentTarget);
        const group = groupFromFormData(formData);
        setCurrentGroup(group);

        if (group.address.country === CountryInputNoOptionChosen) {
            setErrorMessage('Please choose a country');
            return;
        }

        let groupsWithSameName: Group[];
        try {
            groupsWithSameName = await getGroups(group.groupName);
        } catch (error) {
            const message = `Failed to query existing groups: ${getErrorMessage(error)}`;
            void logger.error(message);
            setErrorMessage(message);
            return;
        }
        const existingGroups = groupsWithSameName.filter((group) => group.groupId !== editingGroupId);
        if (existingGroups.length === 0) {
            await submitGroup(group);
            return;
        }
        setExistingGroups(existingGroups);
        setIsExistingGroupModalOpen(true);
    };

    const submitFromModal = async (group: NewGroup) => {
        // Checks have already been done in `submitFromForm`, so we can just submit here
        await submitGroup(group);
    };

    return (
        <div className='p-4 max-w-6xl mx-auto'>
            <h2 className='title'>{title}</h2>

            {errorMessage !== undefined && (
                <ErrorFeedback message={errorMessage} onClose={() => setErrorMessage(undefined)} />
            )}

            <form onSubmit={(event) => void submitFromForm(event)}>
                <div className='border-b border-gray-900/10 pb-12 '>
                    <p className='mt-1 text-sm leading-6 text-gray-600'>
                        The information you enter on this form will be publicly available on your group page.
                    </p>

                    <div className='mt-5 grid grid-cols-1 gap-x-6 gap-y-4 sm:grid-cols-6'>
                        <GroupNameInput defaultValue={defaultGroupData?.groupName} />
                        <EmailContactInput defaultValue={defaultGroupData?.contactEmail ?? ''} />
                        <InstitutionNameInput defaultValue={defaultGroupData?.institution} />
                        <AddressLineOneInput defaultValue={defaultGroupData?.address.line1} />
                        <AddressLineTwoInput defaultValue={defaultGroupData?.address.line2} />
                        <CityInput defaultValue={defaultGroupData?.address.city} />
                        <StateInput defaultValue={defaultGroupData?.address.state} />
                        <PostalCodeInput defaultValue={defaultGroupData?.address.postalCode} />
                        <CountryInput defaultValue={defaultGroupData?.address.country} />
                    </div>

                    <div className='flex justify-end py-8 gap-4 '>
                        <Button type='submit' variant='primary' className='px-4 py-2 rounded-sm'>
                            {buttonText}
                        </Button>
                    </div>
                    <ExistingGroupsModal
                        title='Group name already in use!'
                        isOpen={isExistingGroupModalOpen}
                        onClose={() => setIsExistingGroupModalOpen(false)}
                        newGroup={currentGroup}
                        existingGroups={existingGroups}
                        submitFromModal={submitFromModal}
                        isSubmitting={isSubmitting}
                    />
                </div>
            </form>
        </div>
    );
};

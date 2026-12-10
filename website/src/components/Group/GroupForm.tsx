import { useState, type FC, type FormEvent } from 'react';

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
import { existingGroupNameStep, insdcPreviewStep } from './groupConfirmationSteps.tsx';
import { type GetGroupsResult } from '../../hooks/useGroupOperations.ts';
import { type NewGroup } from '../../types/backend';
import { ErrorFeedback } from '../ErrorFeedback.tsx';
import { Button } from '../common/Button';
import { type ConfirmationWizardStep, displayConfirmationWizard } from '../common/ConfirmationWizard.tsx';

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
     * @returns A submit success or error.
     */
    onSubmit: (group: NewGroup) => Promise<GroupSubmitResult>;
    /**
     * Handler that can be used to check if the name of the group being created is
     * already in use by another group in the database.
     * @param groupName Group name to filter the results by
     * @returns A result object where the `groups` property
     *          is an array of existing Groups
     */
    getGroups: (groupName?: string) => Promise<GetGroupsResult>;
    /**
     * Whether this instance deposits to INSDC. If so, the user is shown how the group's
     * fields will appear in INSDC records before the group is saved.
     */
    enableEnaDeposition?: boolean;
}

export type GroupSubmitSuccess = {
    succeeded: true;
    nextPageHref: string;
};
export type GroupSubmitError = {
    succeeded: false;
    errorMessage: string;
};
export type GroupSubmitResult = GroupSubmitSuccess | GroupSubmitError;

export const GroupForm: FC<GroupFormProps> = ({
    title,
    buttonText,
    defaultGroupData,
    editingGroupId,
    onSubmit,
    getGroups,
    enableEnaDeposition = false,
}) => {
    const [isSubmitting, setIsSubmitting] = useState(false);
    const [errorMessage, setErrorMessage] = useState<string | undefined>(undefined);

    const submitGroup = async (group: NewGroup): Promise<void> => {
        if (isSubmitting) return;

        setIsSubmitting(true);
        try {
            const result = await onSubmit(group);

            if (result.succeeded) {
                window.location.href = result.nextPageHref;
            } else {
                setErrorMessage(result.errorMessage);
            }
        } finally {
            setIsSubmitting(false);
        }
    };

    const submitFromForm = async (e: FormEvent<HTMLFormElement>) => {
        e.preventDefault();
        const formData = new FormData(e.currentTarget);
        const group = groupFromFormData(formData);

        if (group.address.country === CountryInputNoOptionChosen) {
            setErrorMessage('Please choose a country');
            return;
        }

        const existingGroupsResult = await getGroups(group.groupName);
        if (!existingGroupsResult.succeeded) {
            setErrorMessage(existingGroupsResult.errorMessage);
            return;
        }

        const confirmationSteps: ConfirmationWizardStep[] = [];
        const existingGroups = existingGroupsResult.groups.filter((group) => group.groupId !== editingGroupId);
        if (existingGroups.length > 0) {
            confirmationSteps.push(existingGroupNameStep(group, existingGroups));
        }
        if (enableEnaDeposition) {
            confirmationSteps.push(
                insdcPreviewStep({ group, isEdit: editingGroupId !== undefined, confirmButtonText: buttonText }),
            );
        }

        if (confirmationSteps.length === 0) {
            await submitGroup(group);
            return;
        }
        displayConfirmationWizard({
            steps: confirmationSteps,
            ariaLabel: 'Confirm group details',
            onConfirmation: () => void submitGroup(group),
        });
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
                </div>
            </form>
        </div>
    );
};

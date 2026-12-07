import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { closeAll } from 'react-confirm-alert';
import { afterEach, describe, expect, test, vi } from 'vitest';

import { GroupForm, type GroupSubmitResult } from './GroupForm';
import type { GetGroupsResult } from '../../hooks/useGroupOperations';

const MOCK_GROUP = {
    groupId: 1,
    groupName: 'Group Name',
    institution: 'institution',
    contactEmail: 'contact@mail.com',
    address: {
        line1: 'AddressLine1',
        line2: 'AddressLine2',
        city: 'City',
        state: 'state',
        postalCode: '12345',
        country: 'Zimbabwe',
    },
};

const noOpSubmit = () => {
    throw new Error('Not implemented');
};

const WIZARD_NAME = 'Confirm group details';

// Returns a failure so the form doesn't try to navigate away after submitting.
// eslint-disable-next-line @typescript-eslint/require-await
const submitWithoutNavigating = async (): Promise<GroupSubmitResult> => ({
    succeeded: false,
    errorMessage: 'not submitted',
});

// eslint-disable-next-line @typescript-eslint/require-await
const mockGetGroupsWithNoGroups = async (_groupName?: string): Promise<GetGroupsResult> => {
    return {
        succeeded: true,
        groups: [],
    };
};

// eslint-disable-next-line @typescript-eslint/require-await
const mockGetGroupsWithGroup = async (_groupName?: string): Promise<GetGroupsResult> => {
    return {
        succeeded: true,
        groups: [MOCK_GROUP],
    };
};

describe('GroupForm', () => {
    afterEach(() => {
        // The confirmation wizard is rendered by react-confirm-alert outside the tested component tree
        closeAll();
    });

    test('test empty form', () => {
        const formTitle = 'Create group';
        const buttonText = 'Submit';

        render(
            <GroupForm
                title={formTitle}
                buttonText={buttonText}
                onSubmit={noOpSubmit}
                getGroups={mockGetGroupsWithNoGroups}
            />,
        );

        expect(screen.getByRole('heading', { name: formTitle })).toBeVisible();
        expect(screen.getByRole('button', { name: buttonText })).toBeVisible();
        // all text fields by default empty
        screen.getAllByRole('textbox').forEach((field) => expect(field).toHaveValue(''));
        expect(screen.getByRole('combobox')).toHaveValue('Choose a country...');
    });

    test('defaults load correctly', () => {
        render(
            <GroupForm
                title=''
                buttonText=''
                onSubmit={noOpSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithNoGroups}
            />,
        );

        expect(screen.getByLabelText(/group name/i)).toHaveValue(MOCK_GROUP.groupName);
        expect(screen.getByLabelText(/institution/i)).toHaveValue(MOCK_GROUP.institution);
        expect(screen.getByLabelText(/contact/i)).toHaveValue(MOCK_GROUP.contactEmail);
        expect(screen.getByLabelText(/line 1/i)).toHaveValue(MOCK_GROUP.address.line1);
        expect(screen.getByLabelText(/line 2/i)).toHaveValue(MOCK_GROUP.address.line2);
        expect(screen.getByLabelText(/city/i)).toHaveValue(MOCK_GROUP.address.city);
        expect(screen.getByLabelText(/state/i)).toHaveValue(MOCK_GROUP.address.state);
        expect(screen.getByLabelText(/postal/i)).toHaveValue(MOCK_GROUP.address.postalCode);
        expect(screen.getByLabelText(/country/i)).toHaveValue(MOCK_GROUP.address.country);
    });

    test('modal appears after submit when groupName exists', async () => {
        const formTitle = 'Create group';
        const buttonText = 'Submit';
        render(
            <GroupForm
                title={formTitle}
                buttonText={buttonText}
                onSubmit={noOpSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithGroup}
            />,
        );

        expect(screen.queryByText(/group name already in use/i)).not.toBeInTheDocument();

        await userEvent.click(screen.getByRole('button', { name: buttonText }));

        expect(await screen.findByText(/group name already in use/i)).toBeInTheDocument();
    });

    test('submits directly when the name is unused and ENA deposition is disabled', async () => {
        const onSubmit = vi.fn(submitWithoutNavigating);
        render(
            <GroupForm
                title=''
                buttonText='Submit'
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithNoGroups}
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: 'Submit' }));

        await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
        expect(screen.queryByRole('dialog', { name: WIZARD_NAME })).not.toBeInTheDocument();
    });

    test('shows the INSDC preview when ENA deposition is enabled and submits on confirmation', async () => {
        const onSubmit = vi.fn(submitWithoutNavigating);
        render(
            <GroupForm
                title=''
                buttonText='Submit'
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithNoGroups}
                enableEnaDeposition
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: 'Submit' }));

        const dialog = await screen.findByRole('dialog', { name: WIZARD_NAME });
        expect(within(dialog).getByText(/how your group appears in insdc/i)).toBeVisible();
        expect(
            within(dialog).getByText('<organism>: Genome sequencing by Group Name, institution, City, Zimbabwe'),
        ).toBeVisible();
        expect(within(dialog).getByText('institution, City, state, Zimbabwe')).toBeVisible();
        expect(within(dialog).queryByText(/changes don't update records already in insdc/i)).not.toBeInTheDocument();
        expect(onSubmit).not.toHaveBeenCalled();

        await userEvent.click(within(dialog).getByRole('button', { name: 'Submit' }));

        await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(1));
        expect(onSubmit).toHaveBeenCalledWith(expect.objectContaining({ groupName: MOCK_GROUP.groupName }));
    });

    test('mentions that existing INSDC records are not updated when editing', async () => {
        render(
            <GroupForm
                title=''
                buttonText='Update'
                onSubmit={submitWithoutNavigating}
                defaultGroupData={MOCK_GROUP}
                editingGroupId={MOCK_GROUP.groupId}
                getGroups={mockGetGroupsWithGroup}
                enableEnaDeposition
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: 'Update' }));

        const dialog = await screen.findByRole('dialog', { name: WIZARD_NAME });
        // the group being edited doesn't count as a duplicate, so the INSDC preview is the only step
        expect(within(dialog).queryByText(/group name already in use/i)).not.toBeInTheDocument();
        expect(within(dialog).getByText(/changes don't update records already in insdc/i)).toBeVisible();
    });

    test('shows the duplicate name step before the INSDC preview, and cancelling does not submit', async () => {
        const onSubmit = vi.fn(submitWithoutNavigating);
        render(
            <GroupForm
                title=''
                buttonText='Submit'
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithGroup}
                enableEnaDeposition
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: 'Submit' }));

        const dialog = await screen.findByRole('dialog', { name: WIZARD_NAME });
        expect(within(dialog).getByText('Step 1 of 2')).toBeVisible();
        expect(within(dialog).getByText(/group name already in use/i)).toBeVisible();

        await userEvent.click(
            within(dialog).getByRole('button', { name: `Use the name "${MOCK_GROUP.groupName}" anyway` }),
        );
        expect(within(dialog).getByText('Step 2 of 2')).toBeVisible();
        expect(within(dialog).getByText(/how your group appears in insdc/i)).toBeVisible();

        await userEvent.click(within(dialog).getByRole('button', { name: 'Back' }));
        await userEvent.click(within(dialog).getByRole('button', { name: 'Choose another name' }));

        await waitFor(() => expect(screen.queryByRole('dialog', { name: WIZARD_NAME })).not.toBeInTheDocument());
        expect(onSubmit).not.toHaveBeenCalled();
    });
});

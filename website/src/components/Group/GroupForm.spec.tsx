import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, test, vi } from 'vitest';

import { GroupForm } from './GroupForm';

const mockLogError = vi.hoisted(() => vi.fn());
vi.mock('../../clientLogger.ts', () => ({
    getClientLogger: () => ({
        error: mockLogError,
    }),
}));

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

const mockGetGroupsWithNoGroups = (_groupName: string) => Promise.resolve([]);

const mockGetGroupsWithGroup = (_groupName: string) => Promise.resolve([MOCK_GROUP]);

describe('GroupForm', () => {
    beforeEach(() => {
        mockLogError.mockReset();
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

    test('shows an error and re-enables the button when creating the group fails', async () => {
        const buttonText = 'Create group';
        const onSubmit = vi.fn(() => Promise.reject(new Error('backend exploded')));
        render(
            <GroupForm
                title=''
                buttonText={buttonText}
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={mockGetGroupsWithNoGroups}
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: buttonText }));

        expect(await screen.findByText('Failed to create group: backend exploded')).toBeVisible();
        expect(onSubmit).toHaveBeenCalledTimes(1);
        expect(screen.getByRole('button', { name: buttonText })).toBeEnabled();
        expect(mockLogError).toHaveBeenCalledWith('Failed to create group: backend exploded');

        // The form can be submitted again after the failure
        await userEvent.click(screen.getByRole('button', { name: buttonText }));
        await waitFor(() => expect(onSubmit).toHaveBeenCalledTimes(2));
    });

    test('shows an edit error when editing the group fails', async () => {
        const buttonText = 'Update group';
        const onSubmit = vi.fn(() => Promise.reject(new Error('backend exploded')));
        render(
            <GroupForm
                title=''
                buttonText={buttonText}
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                editingGroupId={MOCK_GROUP.groupId}
                getGroups={mockGetGroupsWithGroup}
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: buttonText }));

        expect(await screen.findByText('Failed to edit group: backend exploded')).toBeVisible();
        expect(screen.queryByText(/group name already in use/i)).not.toBeInTheDocument();
        expect(screen.getByRole('button', { name: buttonText })).toBeEnabled();
        expect(mockLogError).toHaveBeenCalledWith(
            `Failed to edit group: backend exploded (groupId ${MOCK_GROUP.groupId})`,
        );
    });

    test('shows an error and does not submit when querying existing groups fails', async () => {
        const buttonText = 'Create group';
        const onSubmit = vi.fn(() => Promise.resolve('/somewhere'));
        const getGroups = vi.fn(() => Promise.reject(new Error('lookup failed')));
        render(
            <GroupForm
                title=''
                buttonText={buttonText}
                onSubmit={onSubmit}
                defaultGroupData={MOCK_GROUP}
                getGroups={getGroups}
            />,
        );

        await userEvent.click(screen.getByRole('button', { name: buttonText }));

        expect(await screen.findByText('Failed to query existing groups: lookup failed')).toBeVisible();
        expect(getGroups).toHaveBeenCalledWith(MOCK_GROUP.groupName);
        expect(onSubmit).not.toHaveBeenCalled();
        expect(mockLogError).toHaveBeenCalledWith('Failed to query existing groups: lookup failed');
    });
});

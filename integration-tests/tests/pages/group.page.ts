import { expect, Page } from '@playwright/test';

interface GroupData {
    name: string;
    email: string;
    institution: string;
    addressLine1: string;
    addressLine2?: string;
    city: string;
    state?: string;
    zipCode: string;
    country: string;
}

export class GroupPage {
    constructor(private page: Page) { }

    async navigateToCreateGroupPage() {
        await this.page.goto('/');
        await this.page.getByRole('link', { name: 'My account' }).click();
        await this.page.getByRole('link', { name: 'Create a new submitting group' }).click();
    }

    // Happily creates duplicate groups with the same name
    async createGroupWithoutCheckingPreexistence(groupData: GroupData): Promise<number> {
        await this.navigateToCreateGroupPage();

        await this.page.getByLabel('Group name*').click();
        await this.page.getByLabel('Group name*').fill(groupData.name);
        await this.page.getByLabel('Group name*').press('Tab');

        await this.page.getByLabel('Contact email address*').click();
        await this.page.getByLabel('Contact email address*').fill(groupData.email);

        await this.page.getByLabel('Institution*').click();
        await this.page.getByLabel('Institution*').fill(groupData.institution);

        await this.page.getByLabel('Address Line 1*').click();
        await this.page.getByLabel('Address Line 1*').fill(groupData.addressLine1);

        if (groupData.addressLine2) {
            await this.page.getByLabel('Address Line 2').click();
            await this.page.getByLabel('Address Line 2').fill(groupData.addressLine2);
        }

        await this.page.getByLabel('City*').click();
        await this.page.getByLabel('City*').fill(groupData.city);

        if (groupData.state) {
            await this.page.getByLabel('State / Province').click();
            await this.page.getByLabel('State / Province').fill(groupData.state);
        }

        await this.page.getByLabel('ZIP / Postal code*').click();
        await this.page.getByLabel('ZIP / Postal code*').fill(groupData.zipCode);

        await this.page.getByLabel('Country*').selectOption(groupData.country);

        await this.page.getByRole('button', { name: 'Create group' }).click();
        await this.clickThroughGroupConfirmationWizardIfShown('Create group');

        // Dynamic assertions using the provided groupData
        await expect(this.page.getByRole('cell', { name: groupData.institution })).toBeVisible();
        await expect(this.page.getByRole('cell', { name: groupData.email })).toBeVisible();

        // Combine address lines if addressLine2 exists
        const fullAddress = groupData.addressLine2
            ? `${groupData.addressLine1} ${groupData.addressLine2}`
            : groupData.addressLine1;
        await expect(this.page.getByRole('cell', { name: fullAddress })).toBeVisible();

        await expect(this.page.getByRole('heading', { name: groupData.name })).toBeVisible();

        // Extract and return the group ID from the URL
        const url = this.page.url();
        const groupId = url.split('/').pop();

        if (!groupId) {
            throw new Error(`Could not determine group ID for group: ${groupData.name}`);
        }

        return parseInt(groupId);
    }

    /** Get the group ID for a given group name
    - Requires that the user is logged in
    - Returns null if the user is not a member of the group
    - Throws an error if the user is a member of multiple groups with the same name */
    async getGroupId(groupName: string): Promise<number | null> {
        await this.page.goto('/user');

        const signInPage = this.page.getByText('Sign in to your account');
        const noGroupText = this.page.getByText(
            'You are not currently a member of a submitting group.',
        );
        const groupLinkLocators = this.page.getByRole('listitem').locator('a[href*="/group/"]');

        const anyOutcome = signInPage.or(noGroupText).or(groupLinkLocators.first());

        await expect(anyOutcome).toBeVisible();

        if (await signInPage.isVisible()) {
            throw new Error('User is not signed in');
        }

        if (await noGroupText.isVisible()) {
            return null;
        }

        const groupLinkLocatorsFiltered = groupLinkLocators.filter({ hasText: groupName });

        const count = await groupLinkLocatorsFiltered.count();

        if (count === 0) {
            return null;
        }

        if (count > 1) {
            throw new Error(`User is a member of multiple groups with name: ${groupName}`);
        }

        const href = await groupLinkLocators.first().getAttribute('href');
        const groupIdStr = href?.split('/').pop();

        if (!groupIdStr) {
            throw new Error(`Could not determine group ID for group: ${groupName}`);
        }

        return parseInt(groupIdStr);
    }

    async getOrCreateGroup(groupData: GroupData, errorIfPresent = false): Promise<number> {
        const groupId = await this.getGroupId(groupData.name);

        if (groupId !== null) {
            if (errorIfPresent) {
                throw new Error(
                    `Group with name ${groupData.name} already exists with ID ${groupId}`,
                );
            }
            return groupId;
        }

        return this.createGroupWithoutCheckingPreexistence(groupData);
    }

    // Creates the group, erroring if a group with the same name already exists
    async createGroup(groupData: GroupData): Promise<number> {
        return this.getOrCreateGroup(groupData, true);
    }

    async goToGroupEditPage() {
        const editButton = this.page.getByRole('link', { name: 'Edit group' });
        await editButton.waitFor({ state: 'visible' });
        await editButton.click();
        await this.page.waitForURL(/\/group\/\d+\/edit/);
    }

    async editGroupName(name: string) {
        await this.page.getByLabel('Group name').fill(name);
    }

    async editInstitution(institution: string) {
        await this.page.getByLabel('Institution').fill(institution);
    }

    async editContactEmail(email: string) {
        await this.page.getByLabel('Email address', { exact: false }).fill(email);
    }

    async editAddressLine1(line1: string) {
        await this.page.getByLabel('Address Line 1').fill(line1);
    }

    async editAddressLine2(line2: string) {
        await this.page.getByLabel('Address Line 2').fill(line2);
    }

    async editCity(city: string) {
        await this.page.getByLabel('City').fill(city);
    }

    async editState(state: string) {
        await this.page.getByLabel('State', { exact: false }).fill(state);
    }

    async editPostalCode(code: string) {
        await this.page.getByLabel('Postal code', { exact: false }).fill(code);
    }

    async finishEditingGroup() {
        await this.page.getByRole('button', { name: 'Update group' }).click();
        await this.clickThroughGroupConfirmationWizardIfShown('Update group');
        await this.page.waitForURL((url) => /^\/group\/\d+\/?$/.test(url.pathname));
    }

    /**
     * After submitting the group form, a confirmation wizard may open: it shows a 'group name already in use'
     * step if other groups have the same name, and an INSDC preview step if the instance deposits to ENA
     * (e.g. preview servers). Clicks through it if it opens; otherwise waits until the group page has loaded.
     */
    private async clickThroughGroupConfirmationWizardIfShown(finalButtonName: string) {
        const dialog = this.page.getByRole('dialog', { name: 'Confirm group details' });
        const groupPageLoaded = this.page.getByRole('link', { name: 'Edit group' });

        await expect(dialog.or(groupPageLoaded)).toBeVisible();
        if (!(await dialog.isVisible())) {
            return;
        }

        const useNameAnywayButton = dialog.getByRole('button', {
            name: /^Use the name .* anyway$/,
        });
        if (await useNameAnywayButton.isVisible()) {
            await useNameAnywayButton.click();
            await useNameAnywayButton.waitFor({ state: 'hidden' });
        }
        // Without ENA deposition, the 'name already in use' step is the last one and has already submitted the form
        const finalButton = dialog.getByRole('button', { name: finalButtonName, exact: true });
        if (await finalButton.isVisible()) {
            await finalButton.click();
        }
        await dialog.waitFor({ state: 'hidden' });
    }

    async verifyUserIsPresent(username: string) {
        await expect(this.page.locator('ul').getByText(username, { exact: true })).toBeVisible();
    }

    async verifyUserIsNotPresent(username: string) {
        await expect(this.page.locator('ul').getByText(username, { exact: true })).toBeHidden();
    }

    async addNewUserToGroup(username: string) {
        const button = this.page.getByRole('button', { name: 'Add user' });
        const field = this.page.getByRole('textbox', { name: 'new user name' });
        await field.fill(username);
        await button.click();
        await this.verifyUserIsPresent(username);
    }

    async removeUserFromGroup(username: string) {
        const button = this.page.getByLabel(`Remove User ${username}`, { exact: true });
        await button.waitFor({ state: 'visible' });
        await button.click();
        await this.page.getByRole('button', { name: 'Confirm' }).click();
    }

    async leaveGroup() {
        const leaveButton = this.page.getByRole('button', { name: 'Leave group' });
        await leaveButton.waitFor({ state: 'visible' });
        await leaveButton.click();

        const confirmButton = this.page.getByRole('button', { name: 'Confirm' });
        await confirmButton.waitFor({ state: 'visible' });
        await confirmButton.click();
        await this.page.waitForURL(/\/user/);
    }
}

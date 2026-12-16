import { test as base } from './console-warnings.fixture';

import { randomUUID } from 'crypto';
import { AuthPage } from '../pages/auth.page';
import { TestAccount } from '../types/auth.types';

type TestFixtures = {
    authenticatedUser: TestAccount;
    testAccount: TestAccount;
};

// Set when seeding a preview: all tests then log in as this existing account instead of registering a new one.
const fixedUsername = process.env.PLAYWRIGHT_TEST_USERNAME;
const fixedPassword = process.env.PLAYWRIGHT_TEST_PASSWORD;

export const test = base.extend<TestFixtures>({
    testAccount: async ({}, use) => {
        const testAccount: TestAccount = {
            username: fixedUsername ?? `test_user_${randomUUID().slice(0, 8)}`,
            password: fixedPassword ?? 'password',
            email: `test_${randomUUID().slice(0, 8)}@test.com`,
            firstName: 'Test',
            lastName: 'User',
            organization: 'Test University',
        };
        await use(testAccount);
    },

    authenticatedUser: async ({ page, testAccount }, use) => {
        const authPage = new AuthPage(page);
        if (fixedUsername !== undefined) {
            if (!(await authPage.login(testAccount.username, testAccount.password))) {
                throw new Error(`Could not log in as ${testAccount.username}`);
            }
        } else {
            await authPage.createAccount(testAccount);
        }
        await use(testAccount);
    },
});

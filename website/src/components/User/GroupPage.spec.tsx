import { render, screen } from '@testing-library/react';
import { describe, expect, test } from 'vitest';

import { GroupPage } from './GroupPage';
import { testAccessToken, testConfig, testDatabaseName, testGroups, testUser } from '../../../vitest.setup';

describe('GroupPage', () => {
    test('test authenticated can edit view', () => {
        render(
            <GroupPage
                prefetchedGroup={testGroups[0]}
                prefetchedUsers={[testUser]}
                clientConfig={testConfig.public}
                accessToken={testAccessToken}
                username={testUser.username}
                userGroups={testGroups}
                organisms={[]}
                databaseName={testDatabaseName}
                loginUrl=''
                dateFieldForGroupGraph={null}
                organismsWithGroupGraphField={[]}
            />,
        );

        const targetString = `to ${testDatabaseName} see full group details`;
        expect(screen.queryByText(targetString)).toBeNull();
        expect(screen.getByText(testGroups[0].contactEmail!)).toBeVisible();
        expect(screen.getByRole('heading', { name: `Sequences available in ${testDatabaseName}` })).toBeVisible();
        expect(screen.getByRole('heading', { name: 'Users' })).toBeVisible();
    });

    test('test authenticated cannot edit view', () => {
        render(
            <GroupPage
                prefetchedGroup={testGroups[0]}
                prefetchedUsers={[testUser]}
                clientConfig={testConfig.public}
                accessToken={testAccessToken}
                username={testUser.username}
                userGroups={[]}
                organisms={[]}
                databaseName={testDatabaseName}
                loginUrl=''
                dateFieldForGroupGraph={null}
                organismsWithGroupGraphField={[]}
            />,
        );

        const targetString = `to ${testDatabaseName} see full group details`;
        expect(screen.queryByText(targetString)).toBeNull();
        expect(screen.getByText(testGroups[0].contactEmail!)).toBeVisible();
        expect(screen.getByRole('heading', { name: `Sequences available in ${testDatabaseName}` })).toBeVisible();
        expect(screen.queryByRole('heading', { name: /users/i })).toBeNull();
    });

    test('test unauthenticated view', () => {
        render(
            <GroupPage
                prefetchedGroup={testGroups[0]}
                prefetchedUsers={undefined}
                clientConfig={testConfig.public}
                accessToken=''
                username=''
                userGroups={[]}
                organisms={[]}
                databaseName={testDatabaseName}
                loginUrl=''
                dateFieldForGroupGraph={null}
                organismsWithGroupGraphField={[]}
            />,
        );

        const targetString = `to ${testDatabaseName} to see contact details for the group.`;
        expect(screen.queryByText(targetString)).toBeVisible();
        expect(screen.queryByText(testGroups[0].contactEmail!)).toBeNull();
        expect(screen.getByRole('heading', { name: `Sequences available in ${testDatabaseName}` })).toBeVisible();
        expect(screen.queryByRole('heading', { name: /users/i })).toBeNull();
    });
});

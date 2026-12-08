import { render, screen } from '@testing-library/react';
import { describe, expect, test } from 'vitest';

import { BulkEditDialog } from './BulkEditDialog.tsx';
import type { IssueGroup } from './groupProcessingIssues.ts';
import { testAccessToken, testConfig, testOrganism } from '../../../vitest.setup.ts';

const dateIssue: IssueGroup = {
    key: 'error|ncbiReleaseDate,sampleCollectionDate|…',
    severity: 'error',
    fields: ['ncbiReleaseDate', 'sampleCollectionDate'],
    template: "Metadata field sampleCollectionDate:'…' is in the future.",
    exampleMessage: "Metadata field sampleCollectionDate:'2099-01-01' is in the future.",
    entries: [{ accession: 'a1', version: 1, submissionId: 's1' }],
    valueCounts: [{ value: '2099-01-01', count: 1 }],
};

function renderDialog(issueGroup: IssueGroup | undefined) {
    render(
        <BulkEditDialog
            isOpen={true}
            onClose={() => {}}
            onEdited={() => {}}
            clientConfig={testConfig.public}
            organism={testOrganism}
            groupId={1}
            accessToken={testAccessToken}
            inputFields={[
                { name: 'authors' },
                { name: 'ncbiReleaseDate' },
                { name: 'sampleCollectionDate', displayName: 'Collection date' },
            ]}
            issueGroup={issueGroup}
            unprocessedCount={0}
        />,
    );
}

describe('BulkEditDialog', () => {
    test('prefills the field the message names and its most common value', () => {
        renderDialog(dateIssue);
        expect(screen.getByRole('combobox', { name: 'Field' })).toHaveValue('sampleCollectionDate');
        expect(screen.getByLabelText('Find')).toHaveValue('2099-01-01');
    });

    test('defaults to the first editable field without an issue group', () => {
        renderDialog(undefined);
        expect(screen.getByRole('combobox', { name: 'Field' })).toHaveValue('authors');
        expect(screen.getByLabelText('Find')).toHaveValue('');
    });
});

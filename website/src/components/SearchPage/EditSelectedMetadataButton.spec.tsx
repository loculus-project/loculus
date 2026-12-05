import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http } from 'msw';
import { describe, expect, it, vi } from 'vitest';

import { EditSelectedMetadataButton } from './EditSelectedMetadataButton';
import { testServer } from '../../../vitest.setup';
import type { InputField } from '../../types/config';
import { downloadBlob } from '../../utils/downloadBlob';

vi.mock('../../utils/downloadBlob', () => ({ downloadBlob: vi.fn() }));

const backendUrl = 'http://backend.dummy';
const organism = 'testOrganism';

const inputFields: InputField[] = [
    { name: 'host', displayName: 'Host' },
    { name: 'country', displayName: 'Country' },
    { name: 'note' },
];

const submitted = [
    { accession: 'A', version: 1, submittedMetadata: { host: 'Homo sapiens', country: 'Kenya', note: null } },
    { accession: 'B', version: 3, submittedMetadata: { host: 'Gallus gallus', country: 'Kenya', note: 'x' } },
];

const mockBackend = () => {
    const requestedFields: (string | null)[] = [];
    const patches: string[] = [];
    testServer.use(
        http.get(`${backendUrl}/${organism}/get-submitted-metadata`, ({ request }) => {
            requestedFields.push(new URL(request.url).searchParams.get('fields'));
            return new Response(submitted.map((entry) => JSON.stringify(entry)).join('\n'));
        }),
        http.post(`${backendUrl}/${organism}/revise-metadata`, async ({ request }) => {
            const file = (await request.formData()).get('metadataFile') as File;
            const text = await file.text();
            patches.push(text);
            const rows = text.trim().split('\n').length - 1;
            return Response.json(
                Array.from({ length: rows }, (_, i) => ({ accession: `X${i}`, version: 2, submissionId: 's' })),
            );
        }),
    );
    return { requestedFields, patches };
};

const renderButton = () => {
    const onRevised = vi.fn();
    render(
        <EditSelectedMetadataButton
            backendUrl={backendUrl}
            accessToken='token'
            organism={organism}
            groupId={1}
            inputFields={inputFields}
            selectedAccessionVersions={['A.1', 'B.3']}
            onRevised={onRevised}
        />,
    );
    return onRevised;
};

describe('EditSelectedMetadataButton', () => {
    it('changes several fields at once and previews every changed field per entry', async () => {
        const { requestedFields, patches } = mockBackend();
        const onRevised = renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        await user.type(screen.getByLabelText('New value 1'), 'Gallus gallus');
        await user.click(screen.getByRole('button', { name: '+ Add field' }));
        expect(screen.getByLabelText('Field 2')).toHaveValue('country');
        await user.type(screen.getByLabelText('New value 2'), 'Uganda');
        await user.click(screen.getByRole('button', { name: 'Preview changes' }));

        expect(await screen.findByText(/2 sequences change \(3 values\)/)).toBeInTheDocument();
        expect(requestedFields).toEqual(['host,country']);
        expect(screen.getAllByTestId('patch-preview-row')).toHaveLength(3);

        await user.click(screen.getByRole('button', { name: 'Revise 2 sequences' }));

        expect(await screen.findByText(/Created 2 revised versions/)).toBeInTheDocument();
        expect(patches).toEqual(['accession\tversion\thost\tcountry\nA\t1\tGallus gallus\tUganda\nB\t3\t\tUganda\n']);
        // The parent clears the selection on onRevised, which unmounts the dialog: only after the result was seen.
        expect(onRevised).not.toHaveBeenCalled();
        await user.click(screen.getAllByRole('button', { name: 'Close' }).at(-1)!);
        expect(onRevised).toHaveBeenCalledOnce();
    });

    it('removes a field row', async () => {
        mockBackend();
        renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        expect(screen.getByRole('button', { name: 'Remove field 1' })).toBeDisabled();
        await user.click(screen.getByRole('button', { name: '+ Add field' }));
        expect(screen.getAllByTestId('patch-field-row')).toHaveLength(2);
        await user.click(screen.getByRole('button', { name: 'Remove field 2' }));
        expect(screen.getAllByTestId('patch-field-row')).toHaveLength(1);
    });

    it('revises different values per entry from an uploaded patch file', async () => {
        const { patches } = mockBackend();
        renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        await user.click(screen.getByRole('tab', { name: 'Upload a patch file' }));
        const file = new File(
            ['accession\tversion\thost\tcountry\nA\t1\tHomo sapiens\tUganda\nB\t3\tGallus gallus\tTanzania\n'],
            'patch.tsv',
        );
        await user.upload(screen.getByLabelText('Patch file'), file);
        await user.click(screen.getByRole('button', { name: 'Preview changes' }));

        expect(await screen.findByText(/2 sequences change \(2 values\)/)).toBeInTheDocument();
        await user.click(screen.getByRole('button', { name: 'Revise 2 sequences' }));

        await waitFor(() => expect(patches).toHaveLength(1));
        expect(patches[0]).toBe('accession\tversion\tcountry\nA\t1\tUganda\nB\t3\tTanzania\n');
    });

    it('shows the problems of an uploaded file instead of a preview', async () => {
        mockBackend();
        renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        await user.click(screen.getByRole('tab', { name: 'Upload a patch file' }));
        await user.upload(screen.getByLabelText('Patch file'), new File(['accession\thost\nZ\tx\n'], 'patch.tsv'));
        await user.click(screen.getByRole('button', { name: 'Preview changes' }));

        expect(await screen.findByTestId('patch-errors')).toHaveTextContent(
            'Line 2: Z is not among the selected sequences.',
        );
        expect(screen.queryByRole('button', { name: /Revise/ })).not.toBeInTheDocument();
    });

    it('builds the template from the picked columns, starting with the fields of the first tab', async () => {
        const { requestedFields } = mockBackend();
        renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        await user.selectOptions(screen.getByLabelText('Field 1'), 'country');
        await user.type(screen.getByLabelText('New value 1'), 'Uganda');
        await user.click(screen.getByRole('tab', { name: 'Upload a patch file' }));

        expect(screen.getByRole('checkbox', { name: 'Country' })).toBeChecked();
        expect(screen.getByRole('checkbox', { name: 'Host' })).not.toBeChecked();
        await user.type(screen.getByLabelText('Filter template columns'), 'note');
        expect(screen.queryByRole('checkbox', { name: 'Host' })).not.toBeInTheDocument();
        await user.click(screen.getByRole('checkbox', { name: 'note' }));
        await user.click(screen.getByRole('button', { name: 'Download template (2 columns)' }));

        await waitFor(() => expect(downloadBlob).toHaveBeenCalledOnce());
        expect(requestedFields).toEqual(['country,note']);
        const blob = vi.mocked(downloadBlob).mock.calls[0][0];
        expect(await blob.text()).toBe('accession\tversion\tcountry\tnote\nA\t1\tKenya\t\nB\t3\tKenya\tx\n');
    });

    it('cannot download a template without columns', async () => {
        mockBackend();
        renderButton();
        const user = userEvent.setup();

        await user.click(screen.getByRole('button', { name: 'Edit metadata of selected (2)' }));
        await user.click(screen.getByRole('tab', { name: 'Upload a patch file' }));

        expect(screen.getByRole('button', { name: 'Download template (0 columns)' })).toBeDisabled();
        await user.click(screen.getByRole('button', { name: 'All' }));
        expect(screen.getByRole('button', { name: 'Download template (3 columns)' })).toBeEnabled();
    });
});

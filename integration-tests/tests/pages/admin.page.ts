import { expect, type Page } from '@playwright/test';

export type AddCitationInput = {
    sourceDOI: string;
    title: string;
    year: number;
    contributors?: string[];
    seqSetAccessionVersions: string[];
};

type EnaEntries = Record<string, { metadata: Record<string, unknown> }>;

export class AdminPage {
    public constructor(public readonly page: Page) {}

    async gotoDashboard() {
        await this.page.goto('/admin/dashboard');
        await this.page.waitForLoadState('networkidle');
    }

    async addCitation(input: AddCitationInput) {
        await this.page.locator('#citation-source-doi').fill(input.sourceDOI);
        await this.page.locator('#citation-title').fill(input.title);
        await this.page.locator('#citation-year').fill(String(input.year));
        if (input.contributors !== undefined) {
            await this.page.locator('#citation-contributors').fill(input.contributors.join('\n'));
        }
        await this.page
            .locator('#citation-seqset-accessions')
            .fill(input.seqSetAccessionVersions.join(', '));
        await this.page.getByRole('button', { name: 'Add citation' }).click();
    }

    getCitationRow(sourceDOI: string) {
        return this.page.getByTestId(`citation-row-${sourceDOI}`);
    }

    async expectCitationVisible(sourceDOI: string) {
        await expect(this.getCitationRow(sourceDOI)).toBeVisible();
    }

    async deleteCitation(sourceDOI: string) {
        const row = this.getCitationRow(sourceDOI);
        await row.getByTestId('delete-citation-button').click();
        await this.page.getByRole('button', { name: 'Confirm' }).click();
        await expect(row).toBeHidden();
    }

    async gotoEnaDashboard() {
        await this.page.goto('/admin/ena-dashboard');
    }

    private get enaCandidates() {
        return this.page.getByRole('region', { name: 'ENA submission candidates' });
    }

    getEnaCandidateRow(submissionId: string) {
        return this.enaCandidates.getByRole('row').filter({ hasText: submissionId });
    }

    /** Expects the project, sample and assembly to be submitted (the latest submissions are on the first page). */
    async expectSubmittedToEna(accessionVersion: string) {
        const row = this.page
            .getByRole('region', { name: 'ENA submissions' })
            .getByRole('row')
            .filter({ has: this.page.getByRole('link', { name: accessionVersion, exact: true }) });
        await expect(row.getByRole('cell', { name: 'SUBMITTED', exact: true })).toHaveCount(3);
    }

    /** Selects the organism and goes through the pages of candidates until the submission ID is shown. */
    async findEnaCandidate(organism: string, submissionId: string): Promise<boolean> {
        const listIsLoaded = this.enaCandidates.getByText(/^Total: \d+$/);
        const nextPageButton = this.enaCandidates.getByRole('button', { name: 'Go to next page' });

        await this.page
            .getByRole('combobox', { name: /^Organism:/ })
            .selectOption({ label: organism });
        await expect(listIsLoaded).toBeVisible();
        while (!(await this.getEnaCandidateRow(submissionId).isVisible())) {
            if (!(await nextPageButton.isVisible()) || (await nextPageButton.isDisabled())) {
                return false;
            }
            await nextPageButton.click();
            await expect(listIsLoaded).toBeVisible();
        }
        return true;
    }

    /** Submits a candidate on the current page, after changing its metadata. */
    async submitEnaCandidate(submissionId: string, editedMetadata: Record<string, string>) {
        await this.getEnaCandidateRow(submissionId).getByRole('checkbox').check();
        await this.page.getByRole('button', { name: 'Review and submit 1 selected' }).click();

        const dialog = this.page.getByRole('dialog', { name: 'Submit to ENA' });
        const textarea = dialog.getByLabel('Entries to submit');
        const entries = JSON.parse(await textarea.inputValue()) as EnaEntries;
        for (const entry of Object.values(entries)) {
            Object.assign(entry.metadata, editedMetadata);
        }
        await textarea.fill(JSON.stringify(entries, null, 2));
        await dialog.getByRole('button', { name: 'Submit', exact: true }).click();

        await expect(this.page.getByText('Added 1 of 1 sequences')).toBeVisible();
    }
}

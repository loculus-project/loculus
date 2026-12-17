import { Page, expect } from '@playwright/test';
import { VersionsPage } from './versions.page';
import { reloadUntil } from '../utils/reload-helpers';

export class SequenceDetailPage {
    constructor(private page: Page) {}

    async goto(accessionVersion: string) {
        await this.page.goto(`/seq/${accessionVersion}`);
        await expect(this.page.getByRole('heading', { name: accessionVersion })).toBeVisible();
    }

    /** Waits until the sequence has all accessions it gets from ENA. The sequence must already be released. */
    async waitForInsdcAccessions(accessionVersion: string) {
        await this.goto(accessionVersion);
        return reloadUntil(
            this.page,
            async () => {
                const text = await this.page.locator('body').innerText();
                return {
                    bioproject: /PRJEB\d+/.exec(text)?.[0],
                    biosample: /SAMEA\d+/.exec(text)?.[0],
                    gca: /GCA_\d+\.\d+/.exec(text)?.[0],
                    insdcAccession: /\bOZ\d+\.\d+/.exec(text)?.[0],
                };
            },
            (accessions) => Object.values(accessions).every((it) => it !== undefined),
            { message: `Expected ${accessionVersion} to have accessions from ENA.` },
        );
    }

    private get unalignedTab() {
        return this.page.getByRole('tab', { name: /unaligned/i });
    }

    private get alignedTab() {
        return this.page.getByRole('tab', { name: /^reference-aligned nucleotide/i }).first();
    }

    async waitForSequenceTabs(timeout = 30000) {
        await expect(this.unalignedTab.or(this.alignedTab).first()).toBeVisible({ timeout });
    }

    async selectUnalignedTab() {
        if (await this.unalignedTab.isVisible()) {
            await this.unalignedTab.click();
        }
    }

    async selectAlignedTab() {
        if (await this.alignedTab.isVisible()) {
            await this.alignedTab.click();
        }
    }

    async expectSequenceContentVisible(timeout = 10000) {
        await expect(this.page.getByText(/[ACGTN]{20,}/)).toBeVisible({ timeout });
    }

    private get revocationBanner() {
        return this.page.getByText('This sequence entry has been revoked!');
    }

    async expectRevocationBanner() {
        await expect(this.revocationBanner).toBeVisible();
    }

    async expectNoRevocationBanner() {
        await expect(this.revocationBanner).not.toBeVisible();
    }

    private get notLatestVersionBanner() {
        return this.page.getByText('This is not the latest version of this sequence entry');
    }

    async expectNotLatestVersionBanner() {
        await expect(this.notLatestVersionBanner).toBeVisible();
    }

    async expectNoNotLatestVersionBanner() {
        await expect(this.notLatestVersionBanner).not.toBeVisible();
    }

    async expectRevocationVersionBanner() {
        await expect(this.page.getByText('This is a revocation version.')).toBeVisible();
    }

    async gotoCompareVersions(): Promise<VersionsPage> {
        const versionLink = this.page.getByText(/Version \d+/);
        await expect(versionLink).toBeVisible();
        await versionLink.click();

        const compareVersionsLink = this.page.getByRole('link', { name: 'Compare versions' });
        await expect(compareVersionsLink).toBeVisible();
        await compareVersionsLink.click();

        return new VersionsPage(this.page);
    }
}

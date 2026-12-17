import { expect, type Page } from '@playwright/test';
import { randomUUID } from 'crypto';

import { test } from '../../fixtures/console-warnings.fixture';
import { AdminPage } from '../../pages/admin.page';
import { AuthPage } from '../../pages/auth.page';
import { EditPage } from '../../pages/edit.page';
import { GroupPage } from '../../pages/group.page';
import { SearchPage } from '../../pages/search.page';
import { SequenceDetailPage } from '../../pages/sequence-detail.page';
import { SingleSequenceSubmissionPage } from '../../pages/submission.page';
import { EBOLA_SUDAN_SHORT_SEQUENCE } from '../../test-helpers/test-data';
import { buildTestGroup } from '../../utils/testGroup';

const ORGANISM = 'ebola-sudan';
const ORGANISM_DISPLAY_NAME = 'Ebola Sudan';

// The ena-deposition pod uses a fake ENA, see ena-submission/test/fake_ena.py.
// These have to be dependent tests: the candidates exclude group 1, which is the group of the readonly setup.
test.describe('ENA dashboard', () => {
    // One after the other: a submission moves the other candidates, possibly to a different page
    test.describe.configure({ mode: 'default', timeout: 360_000 });

    test('a sequence and its revision are submitted to ENA', async ({ page }) => {
        const { accession, submissionId } = await releaseSequenceAsSuperUser(page);

        await submitToEna(page, submissionId);
        const detailPage = new SequenceDetailPage(page);
        const original = await detailPage.waitForInsdcAccessions(`${accession}.1`);

        const editPage = new EditPage(page);
        await editPage.goto(ORGANISM, accession, 1);
        await editPage.fillField('Collection subdivision level 1', 'Paris');
        const reviewPage = await editPage.submitChanges();
        await reviewPage.waitForZeroProcessing();
        await reviewPage.releaseAndGoToReleasedSequences();
        await new SearchPage(page).waitForAccessionVersionInSearch(accession, 2);

        await submitToEna(page, submissionId);
        const revised = await detailPage.waitForInsdcAccessions(`${accession}.2`);

        expect(revised.bioproject).toBe(original.bioproject);
        expect(revised.biosample).toBe(original.biosample);
        expect(revised.insdcAccession).not.toBe(original.insdcAccession);

        const adminPage = new AdminPage(page);
        await adminPage.gotoEnaDashboard();
        await adminPage.expectSubmittedToEna(`${accession}.1`);
        await adminPage.expectSubmittedToEna(`${accession}.2`);
    });

    test('edits on the dashboard are used for the submission to ENA', async ({ page }) => {
        const { accession, submissionId } = await releaseSequenceAsSuperUser(page);
        const suffix = Date.now();
        const bioproject = `PRJEB${suffix}`;
        const biosample = `SAMEA${suffix}`;

        await submitToEna(page, submissionId, {
            bioprojectAccession: bioproject,
            biosampleAccession: biosample,
        });

        const accessions = await new SequenceDetailPage(page).waitForInsdcAccessions(
            `${accession}.1`,
        );
        expect(accessions).toMatchObject({ bioproject, biosample });
    });
});

async function releaseSequenceAsSuperUser(page: Page) {
    expect(await new AuthPage(page).login('superuser', 'superuser')).toBe(true);
    const groupId = await new GroupPage(page).createGroup(buildTestGroup());

    const submissionId = `ena_${randomUUID().slice(0, 8)}`;
    const reviewPage = await new SingleSequenceSubmissionPage(page).completeSubmission(
        {
            submissionId,
            collectionCountry: 'France',
            collectionDate: '2021-05-12',
            authorAffiliations: 'Test Institute, France',
            groupId: groupId.toString(),
        },
        { main: EBOLA_SUDAN_SHORT_SEQUENCE },
    );
    await reviewPage.waitForZeroProcessing();
    const searchPage = await reviewPage.releaseAndGoToReleasedSequences();
    const [{ accession }] = await searchPage.waitForSequencesInSearch(1);
    return { accession, submissionId };
}

/** Submits the sequence on the ENA dashboard and waits until the ena-deposition pod took it off the list. */
async function submitToEna(
    page: Page,
    submissionId: string,
    editedMetadata: Record<string, string> = {},
) {
    const adminPage = new AdminPage(page);
    await adminPage.gotoEnaDashboard();
    expect(await adminPage.findEnaCandidate(ORGANISM_DISPLAY_NAME, submissionId)).toBe(true);
    await adminPage.submitEnaCandidate(submissionId, editedMetadata);

    await expect
        .poll(
            async () => {
                await adminPage.gotoEnaDashboard();
                return adminPage.findEnaCandidate(ORGANISM_DISPLAY_NAME, submissionId);
            },
            { timeout: 60_000, intervals: [2_000] },
        )
        .toBe(false);
}

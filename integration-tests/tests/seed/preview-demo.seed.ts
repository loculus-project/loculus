/**
 * Seed-only: gives a preview a named group with data reviewers look for that the tagged specs leave out,
 * all owned by `preview-demo-user` (password the same) in `Preview demo group`:
 * released Ebola Sudan sequences, a restricted-use entry, an entry with a processing error and a seqset.
 * Each step checks the backend first and skips if its data exists, so re-runs add nothing twice.
 */
import { expect, test, type Page } from '@playwright/test';
import { AuthPage } from '../pages/auth.page';
import { GroupPage } from '../pages/group.page';
import { ReviewPage } from '../pages/review.page';
import { SeqSetPage } from '../pages/seqset.page';
import { SingleSequenceSubmissionPage } from '../pages/submission.page';
import { EBOLA_SUDAN_SHORT_SEQUENCE } from '../test-helpers/test-data';
import { SEED_GROUP, SEED_SEQSET_NAME, SEED_USER, SeedState } from './seed-state';

const EBOLA = 'ebola-sudan';
const RELEASED = [
    { submissionId: 'demo-released-1', country: 'France', date: '2021-05-12' },
    { submissionId: 'demo-released-2', country: 'Uganda', date: '2022-09-20' },
];
const RESTRICTED = 'demo-restricted';
const WITH_ERRORS = 'demo-with-errors';

test.describe.configure({ mode: 'serial' });

test.describe('Preview demo data', { tag: '@seed' }, () => {
    let groupId: number;
    let state: SeedState;

    async function submit(
        page: Page,
        submissionId: string,
        country: string,
        date: string,
        isRestricted = false,
    ) {
        const reviewPage = await new SingleSequenceSubmissionPage(page).completeSubmission(
            {
                submissionId,
                collectionCountry: country,
                collectionDate: date,
                authorAffiliations: SEED_GROUP.institution,
                groupId: groupId.toString(),
                isRestricted,
            },
            { main: EBOLA_SUDAN_SHORT_SEQUENCE },
        );
        await reviewPage.waitForZeroProcessing(180_000);
        return reviewPage;
    }

    async function missing(submissionId: string) {
        return !(await state.hasSubmissionId(EBOLA, groupId, submissionId));
    }

    // The request fixture is per test, so the backend client is rebuilt for each one.
    test.beforeEach(async ({ page, request, baseURL }) => {
        await new AuthPage(page).tryLoginOrRegister(SEED_USER);
        state = await SeedState.create(request, baseURL!);
    });

    test('group', async ({ page }) => {
        groupId = await new GroupPage(page).getOrCreateGroup(SEED_GROUP);
    });

    test('released and restricted-use sequences', async ({ page }) => {
        test.setTimeout(600_000);
        let reviewPage: ReviewPage | undefined;
        for (const seq of RELEASED) {
            if (await missing(seq.submissionId)) {
                reviewPage = await submit(page, seq.submissionId, seq.country, seq.date);
            }
        }
        if (await missing(RESTRICTED)) {
            reviewPage = await submit(page, RESTRICTED, 'Kenya', '2023-03-01', true);
        }
        test.skip(reviewPage === undefined, 'already seeded');
        await reviewPage!.releaseValidSequences();
    });

    test('seqset', async ({ page }) => {
        test.setTimeout(180_000);
        const seqSetPage = new SeqSetPage(page);
        await seqSetPage.gotoList();
        await expect(seqSetPage.getCreateButton()).toBeVisible();
        test.skip(
            (await page.getByRole('cell', { name: SEED_SEQSET_NAME }).count()) > 0,
            'already seeded',
        );

        const accessions = [];
        for (const seq of RELEASED) {
            const entry = await state.latest(EBOLA, groupId, seq.submissionId);
            if (entry === undefined) throw new Error(`${seq.submissionId} missing`);
            accessions.push(entry.accession);
        }
        await seqSetPage.createSeqSet({
            name: SEED_SEQSET_NAME,
            description: 'Seeded on a preview deployment for manual checks',
            focalAccessions: [accessions[0]],
            backgroundAccessions: accessions.slice(1),
        });
        await seqSetPage.expectDetailLayout(
            SEED_SEQSET_NAME,
            'Seeded on a preview deployment for manual checks',
            '1',
        );
    });

    // Last, so that the release above cannot approve it.
    test('sequence left with a processing error', async ({ page }) => {
        test.setTimeout(300_000);
        test.skip(!(await missing(WITH_ERRORS)), 'already seeded');
        // Not a valid country option, so preprocessing reports an error.
        await submit(page, WITH_ERRORS, 'Atlantis', '2024-01-11');
    });
});

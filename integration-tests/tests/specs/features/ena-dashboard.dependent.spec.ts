import { expect } from '@playwright/test';
import { randomUUID } from 'crypto';

import { test } from '../../fixtures/console-warnings.fixture';
import { AdminPage } from '../../pages/admin.page';
import { AuthPage } from '../../pages/auth.page';
import { GroupPage } from '../../pages/group.page';
import { SingleSequenceSubmissionPage } from '../../pages/submission.page';
import { EBOLA_SUDAN_SHORT_SEQUENCE } from '../../test-helpers/test-data';
import { buildTestGroup } from '../../utils/testGroup';

const ORGANISM = 'Ebola Sudan';

// The cluster uses a dummy ENA URL (see values_e2e_and_dev.yaml), so this only tests the way to the ena-deposition pod.
// This has to be a dependent test: the candidates exclude group 1, which is the group of the readonly setup.
test.describe('ENA dashboard', () => {
    test('a super user can edit a new sequence and submit it to the ENA deposition pod', async ({
        page,
    }) => {
        test.setTimeout(240_000);

        const loggedIn = await new AuthPage(page).login('superuser', 'superuser');
        expect(loggedIn).toBe(true);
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
        await reviewPage.releaseValidSequences();

        const adminPage = new AdminPage(page);
        await adminPage.gotoEnaDashboard();
        expect(await adminPage.findEnaCandidate(ORGANISM, submissionId)).toBe(true);

        const authors = 'Edited, Author';
        const { sentEntries, inserted } = await adminPage.editAndSubmitEnaCandidate(submissionId, {
            authors,
        });
        const [accessionVersion] = Object.keys(sentEntries);
        expect(sentEntries[accessionVersion].metadata).toMatchObject({ submissionId, authors });
        expect(inserted).toEqual([accessionVersion]);

        // The pod sends empty external metadata to the backend, which takes the sequence off the list
        await expect
            .poll(
                async () => {
                    await adminPage.gotoEnaDashboard();
                    return adminPage.findEnaCandidate(ORGANISM, submissionId);
                },
                { timeout: 60_000, intervals: [5_000] },
            )
            .toBe(false);
    });
});

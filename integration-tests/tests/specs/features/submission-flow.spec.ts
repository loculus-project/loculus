import { expect } from '@playwright/test';
import { test } from '../../fixtures/group.fixture';
import { join } from 'path';
import { BulkSubmissionPage, SingleSequenceSubmissionPage } from '../../pages/submission.page';
import { NavigationPage } from '../../pages/navigation.page';
import { ReviewPage } from '../../pages/review.page';
import { reloadUntilVisible } from '../../utils/reload-helpers';
import { confirmationWizard } from '../../utils/confirmation-wizard-helpers';

test.describe('Submission flow', () => {
    test('submission page shows group creation button when not in a group', async ({
        page,
        authenticatedUser,
    }) => {
        void authenticatedUser;
        const submissionPage = new SingleSequenceSubmissionPage(page);
        await submissionPage.navigateToOrganism('Ebola Sudan');
        const navigation = new NavigationPage(page);
        await navigation.clickSubmitSequences();
        await page.getByRole('link', { name: 'create a submitting group' }).click();
    });

    test('basic file upload submission flow works', async ({ page, groupId }) => {
        test.setTimeout(120_000);
        void groupId;

        const testFilesDir = join(__dirname, '../../test-data');
        const sequencesFile = join(testFilesDir, 'cchfv_test_sequences.fasta');
        const metadataFile = join(testFilesDir, 'cchfv_test_metadata.tsv');

        const submissionPage = new BulkSubmissionPage(page);
        await submissionPage.navigateToSubmissionPage('Crimean-Congo Hemorrhagic Fever Virus');

        await page.getByTestId('sequence_file').setInputFiles(sequencesFile);
        await page.getByTestId('metadata_file').setInputFiles(metadataFile);

        await page.getByLabel('I confirm that I have the legal right').check();
        await page.getByLabel('I confirm I have not and will').check();

        await page.getByRole('button', { name: 'Upload', exact: true }).click();

        await expect(page.getByText('Step 1 of 3')).toBeVisible();
        await page.getByRole('button', { name: 'Continue under Open terms' }).click();

        await expect(page.getByText('Step 2 of 3')).toBeVisible();
        await expect(
            page.getByRole('heading', { name: 'Are first and last names assigned correctly?' }),
        ).toBeVisible();
        const firstAuthor = page.getByRole('row').filter({ hasText: 'Ammar' });
        await expect(firstAuthor.getByRole('cell')).toHaveText(['M.', 'Ammar']);
        await page.getByRole('button', { name: 'Names are correct' }).click();

        await expect(page.getByText('Step 3 of 3')).toBeVisible();
        await expect(page.getByRole('heading', { name: 'What happens next' })).toBeVisible();
        await confirmationWizard(page).getByRole('button', { name: 'Upload', exact: true }).click();

        await expect(
            page.getByRole('heading', { name: 'Review pending submissions' }),
        ).toBeVisible();

        const reviewPage = new ReviewPage(page);
        await reviewPage.releaseAndGoToReleasedSequences();

        await reloadUntilVisible(page, page.getByRole('cell', { name: 'Pakistan' }));

        await page.getByRole('cell', { name: 'Pakistan' }).click();
        await page.waitForSelector('text="test_NIHPAK-19"');
        await page.waitForSelector('text="NC_005302.1"'); // reference
    });

    test('basic form submission flow works', { tag: '@seed' }, async ({ page, groupId }) => {
        test.setTimeout(120_000);
        void groupId;
        const submissionPage = new SingleSequenceSubmissionPage(page);

        await submissionPage.navigateToSubmissionPage('Crimean-Congo Hemorrhagic Fever Virus');
        await submissionPage.fillSubmissionForm({
            submissionId: 'XF499',
            collectionCountry: 'Colombia',
            collectionDate: '2021-12-12',
            authorAffiliations: 'Research Lab, University of Example',
        });
        await submissionPage.fillSequenceData({
            fastaHeaderL:
                'CCACATTGACACAGANAGCTCCAGTAGTGGTTCTCTGTCCTTATTAAACCATGGACTTCTTAAGAAACCTTGACTGGACTCAGGTGATTGCTAGTCAGTATGTGACCAATCCCAGGTTTAATATCTCTGATTACTTCGAGATTGTTCGACAGCCTGGTGACGGGAACTGTTTCTACCACAGTATAGCTGAGTTAACCATGCCCAACAAAACAGATCACTCATACCATAACATCAAACATCTGACTGAGGTGGCAGCACGGAAGTATTATCAGGAGGAGCCGGAGGCTAAGCTCATTGGCCTGAGTCTGGAAGACTATCTTAAGAGGATGCTATCTGACAACGAATGGGGATCGACTCTTGAGGCATCTATGTTGGCTAAGGAAATGGGTATTACTATCATCATTTGGACTGTTGCAGCCAGTGACGAAGTGGAAGCAGGCATAAAGTTTGGTGATGGTGATGTGTTTACAGCCGTGAATCTTCTGCACTCCGGACAGACACACTTTGATGCCCTCAGAATACTGCCNCANTTTGAGGCTGACACAAGAGAGNCCTTNAGTCTGGTAGACAANNTNATAGCTGTGGACCANNTGACCTCNTCTTCAAGTGATGAANTGCAGGACTANGAAGANCTTGCTTTAGCACTTACNAGNGCGGAAGAACCATNTAGACGGTCTAGCNTGGATGAGGTNACCCTNTCTAAGAAACAAGCAGAGNTATTGAGGCAGAAGGCATCTCAGTTGTCNAAACTGGTTAATAAAAGTCAGAACATACCGACTAGAGTTGGCAGGGTTCTGGACTGTATGTTTAACTGCAAACTATGTGTTGAAATATCAGCTGACACTCTAATTCTGCGACCAGAATCTAAAGAAAGAATTGG',
            fastaHeaderM:
                'GTGGATTGAGCATCTTAATTGCAGCATACTTGTCAACATCATGCATATATCATTGATGTATGCAGTTTTCTGCTTGCAGCTGTGCGGTCTAGGGAAAACTAACGGACTACACAATGGGACTGAACACAATAAGACACACGTTATGACAACGCCTGATGACAGTCAGAGCCCTGAACCGCCAGTGAGCACAGCCCTGCCTGTCACACCGGACCCTTCCACTGTCACACCTACAACACCAGCCAGCGGATTAGAAGGCTCAGGAGAGGTTCACACATCCTCTCCAATCACCACCAAGGGTTTGTCTCTGCCGGGGGCTACATCTGAGCTCCCTGCGACTACTAGCATAGTCACTTCAGGTGCAAGTGATGCCGATTCTAGCACACAGGCAGCCAGAGACACCCCTAAACCATCAGTCCGCACGAGTCTGCCCAACAGCCCTAGCACACCATCCACACCACAAGGCACACACCATCCCGTGAGGAGTCTGCTTTCAGTCACGAGCCCTAAGCCAGAAGAAACACCAACACCGTCAAAATCAAGCAAAGATAGCTCAGCAACCAACAGTCCTCACCCAGCCGCCAGCAGACCAACAACCCCTCCCACAACAGCCCAGAGACCCGCTGAAAACAACAGCCACAACACCACCGAACAGCTTGAGTCCTTAACACAATTAGCAACTTCAGGTTCAATGATCTCTCCAACACAGACAGTCCTCCCAAAGAGTGTTACTTCTATAGCCATTCAAGACATTCATCCCAGCCCAACAAATAGGTCTAAAAGAAACCTTGATATGGAAATAATCT',
            fastaHeaderS:
                'GTGTTCTCTTGAGTGTTGGCAAAATGGAAAACAAAATCGAGGTGAACAACAAAGATGAGATGAACAAATGGTTTGAGGAGTTCAAGAAAGGAAATGGACTTGTGGACACTTTCACAAACTCNTATTCCTTTTGTGAAAGCGTNCCAAATCTGGACAGNTTTGTNTTCCAGATGGCNAGTGCCACTGATGATGCACAAAANGANTCCATCTACGCATCTGCNCTGGTGGANGCAACCAAATTTTGTGCACCTATATACGAGTGTGCTTGGGCTAGCTCCACTGGCATTGTTAAAAAGGGACTGGAGTGGTTCGAGAAAAATGCAGGAACCATTAAATCCTGGGATGAGAGTTATACTGAGCTTAAAGTTGAAGTTCCCAAAATAGAACAACTCTCCAACTACCAGCAGGCTGCTCTCAAATGGAGAAAAGACATAGGCTTCCGTGTCAATGCAAATACGGCAGCTTTGAGTAACAAAGTCCTAGCAGAGTACAAAGTTCCTGGCGAGATTGTAATGTCTGTCAAAGAGATGTTGTCAGATATGATTAGAAGNAGGAACCTGATTCTCAACAGAGGTGGTGATGAGAACCCACGCGGCCCAGTTAGCCGTGAACATGTGGAGTGGTGC',
        });
        await submissionPage.acceptTerms();
        const reviewPage = await submissionPage.submitSequence();

        await expect(
            page.getByRole('heading', { name: 'Review pending submissions' }),
        ).toBeVisible();

        await reviewPage.releaseAndGoToReleasedSequences();

        await reloadUntilVisible(page, page.getByRole('cell', { name: 'Colombia' }));

        await page.getByRole('cell', { name: 'Colombia' }).click();
        await page.waitForSelector('text="Research Lab, University of Example"');
        await page.waitForSelector('text="NC_005301.3"'); // reference
        await page.waitForSelector('text="NC_005300.2"');
        await page.waitForSelector('text="NC_005302.1"');
    });
});

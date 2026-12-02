import { expect } from '@playwright/test';
import { test } from '../../../fixtures/console-warnings.fixture';
import { SearchPage } from '../../../pages/search.page';

test.describe('Column Visibility', () => {
    let searchPage: SearchPage;

    test.beforeEach(({ page }) => {
        searchPage = new SearchPage(page);
    });

    test('should show possibly-visible columns and hide always-hidden ones in the customization modal', async ({
        page,
    }) => {
        await searchPage.ebolaSudan();
        await page.getByText('Customize columns').click();

        const visibleColumn = page.getByRole('checkbox', { name: 'Author affiliations' });
        await visibleColumn.waitFor();
        await expect(visibleColumn).toBeVisible();
        await expect(
            page.getByRole('checkbox', { name: 'Collection date (lower bound)' }),
        ).toBeHidden();
    });
});

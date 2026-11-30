import { describe, expect, it } from 'vitest';

import { toAccessionVersions } from './DownloadSubmittedDataButton';

describe('toAccessionVersions', () => {
    it('keeps the specific version of each selected accession', () => {
        expect(toAccessionVersions(['LOC_1.1', 'LOC_2.3'])).toEqual([
            { accession: 'LOC_1', version: 1 },
            { accession: 'LOC_2', version: 3 },
        ]);
    });

    it('deduplicates identical accession versions', () => {
        expect(toAccessionVersions(['LOC_1.1', 'LOC_1.1'])).toEqual([{ accession: 'LOC_1', version: 1 }]);
    });

    it('throws if a version is missing', () => {
        expect(() => toAccessionVersions(['LOC_1'])).toThrow('Could not determine version of LOC_1');
    });
});

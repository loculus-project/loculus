import { describe, expect, it } from 'vitest';

import {
    applyAuthorFix,
    checkAuthorList,
    fixRemoveDuplicates,
    fixSeparators,
    fixSplitUnspaced,
    fixSwapNames,
    rewriteAuthorColumns,
} from './authorChecks';

// Invented names only.
const kinds = (authors: string, batch: string[] = []) =>
    checkAuthorList(
        authors,
        batch.map((b, i) => ({ authors: b, numberOfEntries: i === 0 ? 5 : 1 })),
    ).map((w) => w.kind);

describe('checkAuthorList', () => {
    it('has no warnings for a well-formed list', () => {
        expect(kinds('Smith, Anna; Perez, Tom J.; Xu,')).toEqual([]);
        expect(kinds("O'Brien, Aoife; van der Berg, Jan; Müller-Lund, Åsa")).toEqual([]);
    });

    it.each([
        ['Smith, Anna and Perez, Tom', ['mixedSeparators']],
        ['Smith, Anna & Perez, Tom', ['mixedSeparators']],
        ['Smith, Anna\nPerez, Tom', ['mixedSeparators']],
        ['Smith, Anna, Perez, Tom', ['mixedSeparators']],
    ])('flags separators in %j', (authors, expected) => {
        expect(kinds(authors)).toEqual(expected);
    });

    it('flags names without comma, and single words without a fix', () => {
        const warnings = checkAuthorList('Anna Xu; Smith, Tom; Plato');
        expect(warnings.map((w) => w.kind)).toEqual(['singleToken', 'singleToken']);
        expect(warnings[0].fix?.kind).toBe('splitUnspaced');
        expect(warnings[1].fix).toBeUndefined();
    });

    it('flags duplicates ignoring case and spacing', () => {
        expect(kinds('Smith, Anna; Perez, Tom; smith,  anna')).toEqual(['duplicate']);
    });

    it('flags reversed order from initials in the last-name slot', () => {
        expect(kinds('A., Smith; T. J., Perez')).toEqual(['likelyReversed']);
    });

    it('flags reversed order from batch consistency, but not when names are ambiguous', () => {
        const batch = ['Smith, Anna; Perez, Tom', 'Anna, Smith; Tom, Perez'];
        expect(kinds('Anna, Smith; Tom, Perez', batch)).toEqual(['likelyReversed']);
        expect(kinds('Smith, Anna; Perez, Tom', batch)).toEqual([]);
        // a single odd author in an otherwise fine list is not enough
        expect(kinds('Smith, Anna; Perez, Tom; Anna, Smith', batch)).toEqual([]);
    });
});

describe('fixes', () => {
    it('normalises separators', () => {
        expect(fixSeparators('Smith, Anna and Perez, Tom & Xu, Li')).toBe('Smith, Anna; Perez, Tom; Xu, Li');
        expect(fixSeparators('Smith, Anna\nPerez, Tom')).toBe('Smith, Anna; Perez, Tom');
    });

    it('pairs comma-only lists and splits unspaced names', () => {
        expect(fixSplitUnspaced('Smith, Anna, Perez, Tom')).toBe('Smith, Anna; Perez, Tom');
        expect(fixSplitUnspaced('Anna Maria Xu; Perez, Tom')).toBe('Xu, Anna Maria; Perez, Tom');
        expect(fixSplitUnspaced('Plato; Perez, Tom')).toBe('Plato; Perez, Tom');
    });

    it('swaps names and keeps unparseable authors', () => {
        expect(fixSwapNames('Anna, Smith; Tom J., Perez; Plato')).toBe('Smith, Anna; Perez, Tom J.; Plato');
    });

    it('removes duplicates', () => {
        expect(fixRemoveDuplicates('Smith, Anna; Perez, Tom; SMITH, anna')).toBe('Smith, Anna; Perez, Tom');
    });

    it('makes the warning go away', () => {
        for (const bad of ['Smith, Anna and Perez, Tom', 'Anna Xu; Perez, Tom', 'A., Smith; T., Perez']) {
            const [warning] = checkAuthorList(bad);
            const fixed = applyAuthorFix(warning.fix!.kind, bad);
            expect(checkAuthorList(fixed)).toEqual([]);
        }
    });
});

describe('rewriteAuthorColumns', () => {
    const tsv = 'id\tauthors\tcountry\nA\tAnna Xu\tFrance\nB\tSmith, Tom\tChile\nC\tAnna Xu\tPeru\n';

    it('rewrites matching cells in all rows only in author columns', () => {
        const out = rewriteAuthorColumns(tsv, ['authors'], new Map([['Anna Xu', 'Xu, Anna']]));
        expect(out).toBe('id\tauthors\tcountry\nA\tXu, Anna\tFrance\nB\tSmith, Tom\tChile\nC\tXu, Anna\tPeru\n');
    });

    it('returns the input when nothing is replaced', () => {
        expect(rewriteAuthorColumns(tsv, ['authors'], new Map())).toBe(tsv);
    });
});

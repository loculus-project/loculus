import Papa from 'papaparse';

import { type AuthorListOccurrence, parseAuthors } from './authorNames';

/**
 * Heuristic checks on the author lists of a batch, each with an optional fix that rewrites the list.
 * Preprocessing stays the source of truth; these only help submitters notice what the citation will look like.
 */
export type AuthorFixKind = 'separators' | 'splitUnspaced' | 'swapNames' | 'removeDuplicates';

export type AuthorWarning = {
    kind: 'mixedSeparators' | 'singleToken' | 'likelyReversed' | 'duplicate';
    message: string;
    fix?: { kind: AuthorFixKind; label: string };
};

const NON_SEMICOLON_SEPARATORS = /\s+and\s+|\s*&\s*|\s*\n\s*|\s*\/\s*/;
const INITIALS_ONLY = /^(\p{Lu}\.?[\s-]*)+$/u;

const normalizeKey = (firstName: string, lastName: string) => `${lastName}, ${firstName}`.toLowerCase();

const formatAuthor = (lastName: string, firstName: string) => `${lastName}, ${firstName}`.trim();

const joinAuthors = (authors: string[]) => authors.join('; ');

/** Replaces `and`, `&`, `/` and line breaks between authors by semicolons. */
export const fixSeparators = (authors: string): string =>
    authors
        .split(';')
        .flatMap((chunk) => chunk.split(NON_SEMICOLON_SEPARATORS))
        .map((author) => author.trim())
        .filter((author) => author !== '')
        .join('; ');

/**
 * Re-pairs `Smith, Anna, Jones, Tom` (commas only, even number of parts) into `Smith, Anna; Jones, Tom`
 * and turns `Anna Xu` into `Xu, Anna` (last word is the last name). Authors that are already fine are kept.
 */
export const fixSplitUnspaced = (authors: string): string => {
    const chunks = authors
        .split(';')
        .map((c) => c.trim())
        .filter((c) => c !== '');
    const result: string[] = [];
    for (const chunk of chunks) {
        const parts = chunk.split(',').map((p) => p.trim());
        if (parts.length > 2 && parts.length % 2 === 0 && parts.every((p) => p !== '')) {
            for (let i = 0; i < parts.length; i += 2) result.push(formatAuthor(parts[i], parts[i + 1]));
        } else if (parts.length === 1) {
            const words = chunk.split(/\s+/);
            result.push(words.length > 1 ? formatAuthor(words[words.length - 1], words.slice(0, -1).join(' ')) : chunk);
        } else {
            result.push(chunk);
        }
    }
    return joinAuthors(result);
};

/** Swaps last and first name for every author that has both. */
export const fixSwapNames = (authors: string): string =>
    joinAuthors(
        parseAuthors(authors).map((a) =>
            a.status === 'ok' && a.firstName !== '' ? formatAuthor(a.firstName, a.lastName) : rawOf(a),
        ),
    );

const rawOf = (a: ReturnType<typeof parseAuthors>[number]) =>
    a.status === 'ok' ? formatAuthor(a.lastName, a.firstName) : a.raw;

/** Drops authors that appear more than once (ignoring case and spacing), keeping the first occurrence. */
export const fixRemoveDuplicates = (authors: string): string => {
    const seen = new Set<string>();
    const kept: string[] = [];
    for (const a of parseAuthors(authors)) {
        const key = a.status === 'ok' ? normalizeKey(a.firstName, a.lastName) : a.raw.toLowerCase();
        if (seen.has(key)) continue;
        seen.add(key);
        kept.push(rawOf(a));
    }
    return joinAuthors(kept);
};

const FIXES: Record<AuthorFixKind, (authors: string) => string> = {
    separators: fixSeparators,
    splitUnspaced: fixSplitUnspaced,
    swapNames: fixSwapNames,
    removeDuplicates: fixRemoveDuplicates,
};

export const applyAuthorFix = (kind: AuthorFixKind, authors: string): string => FIXES[kind](authors);

/**
 * Warnings for one author list. `batch` is every list of the submission: a name that appears in the family slot
 * of one author and the given slot of others is the signal that the order is reversed.
 */
export const checkAuthorList = (authors: string, batch: AuthorListOccurrence[] = []): AuthorWarning[] => {
    const warnings: AuthorWarning[] = [];

    const hasOtherSeparators = NON_SEMICOLON_SEPARATORS.test(authors);
    const looksCommaOnly = !authors.includes(';') && authors.split(',').length > 2;
    if (hasOtherSeparators || looksCommaOnly) {
        warnings.push({
            kind: 'mixedSeparators',
            message: hasOtherSeparators
                ? 'Authors should be separated by semicolons only (found "and", "&", "/" or a line break).'
                : 'Several commas but no semicolon: authors should be separated by semicolons.',
            fix: {
                kind: looksCommaOnly && !hasOtherSeparators ? 'splitUnspaced' : 'separators',
                label: looksCommaOnly && !hasOtherSeparators ? 'Pair names into "Last, First; …"' : 'Use semicolons',
            },
        });
    }

    const parsed = parseAuthors(authors);

    const unspaced = parsed.filter((a) => a.status === 'missingComma' && /\s/.test(a.raw));
    const singleWord = parsed.filter((a) => a.status === 'missingComma' && !/\s/.test(a.raw));
    if (unspaced.length > 0 && !hasOtherSeparators) {
        warnings.push({
            kind: 'singleToken',
            message: `No comma between last and first name in ${unspaced.map((a) => `"${(a as { raw: string }).raw}"`).join(', ')}.`,
            fix: { kind: 'splitUnspaced', label: 'Treat last word as last name' },
        });
    }
    if (singleWord.length > 0) {
        warnings.push({
            kind: 'singleToken',
            message: `Single-word name${singleWord.length > 1 ? 's' : ''}: ${singleWord
                .map((a) => `"${(a as { raw: string }).raw}"`)
                .join(', ')}. Write "Last," if the first name is unknown.`,
        });
    }

    const ok = parsed.filter((a): a is Extract<typeof a, { status: 'ok' }> => a.status === 'ok');

    const seen = new Set<string>();
    const duplicates = new Set<string>();
    for (const a of ok) {
        const key = normalizeKey(a.firstName, a.lastName);
        if (seen.has(key)) duplicates.add(formatAuthor(a.lastName, a.firstName));
        seen.add(key);
    }
    if (duplicates.size > 0) {
        warnings.push({
            kind: 'duplicate',
            message: `Listed more than once: ${Array.from(duplicates)
                .map((d) => `"${d}"`)
                .join(', ')}.`,
            fix: { kind: 'removeDuplicates', label: 'Remove duplicates' },
        });
    }

    const reversed = ok.filter(
        (a) => a.firstName !== '' && INITIALS_ONLY.test(a.lastName) && !INITIALS_ONLY.test(a.firstName),
    );
    const lastSlotCount = new Map<string, number>();
    const firstSlotCount = new Map<string, number>();
    const bump = (map: Map<string, number>, name: string, by: number) => map.set(name, (map.get(name) ?? 0) + by);
    for (const list of batch) {
        for (const a of parseAuthors(list.authors)) {
            if (a.status !== 'ok') continue;
            bump(lastSlotCount, a.lastName.toLowerCase(), list.numberOfEntries);
            if (a.firstName !== '') bump(firstSlotCount, a.firstName.toLowerCase(), list.numberOfEntries);
        }
    }
    // Names that the rest of the batch mostly uses as given names but this author puts in the family slot
    const reversedByBatch = ok.filter(
        (a) =>
            a.firstName !== '' &&
            (firstSlotCount.get(a.lastName.toLowerCase()) ?? 0) > (lastSlotCount.get(a.lastName.toLowerCase()) ?? 0) &&
            (lastSlotCount.get(a.firstName.toLowerCase()) ?? 0) > (firstSlotCount.get(a.firstName.toLowerCase()) ?? 0),
    );
    const reversedAuthors = Array.from(new Set([...reversed, ...reversedByBatch]));
    if (reversedAuthors.length > 0 && reversedAuthors.length >= ok.length / 2) {
        warnings.push({
            kind: 'likelyReversed',
            message: `Last and first name look swapped, e.g. "${formatAuthor(reversedAuthors[0].lastName, reversedAuthors[0].firstName)}".`,
            fix: { kind: 'swapNames', label: 'Swap last and first name' },
        });
    }

    return warnings;
};

/**
 * Rewrites the given author columns of a metadata TSV, replacing every cell found in `replacements`
 * by its new value. Other cells and columns are kept as they are.
 */
export const rewriteAuthorColumns = (
    tsv: string,
    authorsFields: string[],
    replacements: Map<string, string>,
): string => {
    if (replacements.size === 0) return tsv;
    const parsed = Papa.parse<string[]>(tsv, { delimiter: '\t', skipEmptyLines: true });
    if (parsed.data.length === 0) return tsv;
    const [header, ...rows] = parsed.data;
    const indices = header
        .map((column, index) => (authorsFields.includes(column.trim()) ? index : -1))
        .filter((index) => index !== -1);
    const fixedRows = rows.map((row) =>
        row.map((cell, index) => (indices.includes(index) ? (replacements.get(cell.trim()) ?? cell) : cell)),
    );
    return Papa.unparse([header, ...fixedRows], { delimiter: '\t', newline: '\n' }) + '\n';
};

import { Fragment, type ReactNode } from 'react';

const TRAILING_PUNCTUATION = '.,;:!?\'"';

/**
 * Splits a word like `(https://example.com/a).` into the text before the URL, the URL and the text after it.
 * A closing parenthesis stays in the URL only if the URL also contains its opening one.
 */
const splitUrl = (word: string): [string, string, string] | undefined => {
    const start = word.startsWith('(') ? 1 : 0;
    if (!word.startsWith('http://', start) && !word.startsWith('https://', start)) return undefined;

    const candidate = word.slice(start);
    let unmatchedClosing = candidate.split(')').length - candidate.split('(').length;
    let end = candidate.length;
    while (end > 0) {
        const char = candidate.charAt(end - 1);
        if (char === ')' && unmatchedClosing > 0) unmatchedClosing--;
        else if (!TRAILING_PUNCTUATION.includes(char)) break;
        end--;
    }
    return [word.slice(0, start), candidate.slice(0, end), candidate.slice(end)];
};

/**
 * Renders text with http://links and https://links.
 */
export const TextWithLinks = ({ text }: { text: string }): ReactNode => {
    if (!text.includes('http://') && !text.includes('https://')) return text;

    const inputParts = text.split(' ');
    return inputParts
        .map((part, i) => {
            const urlParts = splitUrl(part);
            if (urlParts === undefined) return part;
            const [before, url, after] = urlParts;
            return (
                <Fragment key={i}>
                    {before}
                    <a href={url} className='text-primary-600 underline' target='_blank' rel='noopener noreferrer'>
                        {url}
                    </a>
                    {after}
                </Fragment>
            );
        })
        .flatMap((part, i) => (i < inputParts.length - 1 ? [part, ' '] : part));
};

/**
 * Renders text with basic inline markdown formatting.
 * Supports: `code` and (optionally) http://links or https://links.
 */
export const FormattedText = ({ text, formatLinks = false }: { text: string; formatLinks?: boolean }): ReactNode => {
    const processLinks = (input: string) => (formatLinks ? <TextWithLinks text={input} /> : input);

    const parts = text.split('`');
    if (parts.length < 3) {
        return processLinks(text);
    }
    // Only process matched pairs; if odd number of parts, treat trailing unmatched backtick as plain text
    const pairedLength = parts.length % 2 === 0 ? parts.length - 1 : parts.length;
    return parts.map((part, i) =>
        i % 2 === 1 && i < pairedLength ? (
            <code key={i} className='rounded-sm bg-black/10 px-1 py-0.5 font-mono text-sm'>
                {part}
            </code>
        ) : i >= pairedLength ? (
            <Fragment key={i}>{processLinks('`' + part)}</Fragment>
        ) : (
            <Fragment key={i}>{processLinks(part)}</Fragment>
        ),
    );
};

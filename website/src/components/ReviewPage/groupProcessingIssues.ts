import type { ProcessingAnnotation, SequenceEntryStatus } from '../../types/backend.ts';

export type IssueSeverity = 'error' | 'warning';

export type IssueGroupEntry = {
    accession: string;
    version: number;
    submissionId: string;
};

export type IssueGroup<E = IssueGroupEntry> = {
    key: string;
    severity: IssueSeverity;
    /** Input metadata fields the annotation points at (falls back to processed fields). */
    fields: string[];
    /** The message with values replaced by `…`, so that messages differing only in values group together. */
    template: string;
    exampleMessage: string;
    /** Extra explanation shown with the group, e.g. the accepted options. Taken from the first issue that has one. */
    hint?: string;
    entries: E[];
    /** Values found in the messages of this group (quoted strings or numbers), with entry counts. */
    valueCounts: { value: string; count: number; suggestion?: string }[];
};

/** One error or warning of one entry, in the shape shared by the review page and the submission preflight. */
export type IssueItem<E> = {
    entry: E;
    severity: IssueSeverity;
    fields: string[];
    message: string;
    /** Values to count for this issue; defaults to the values found in the message. */
    values?: string[];
    hint?: string;
    /** A suggested replacement per value, e.g. the closest accepted option. */
    suggestions?: Record<string, string>;
};

const PLACEHOLDER = '…';

const quotedValue = /'([^']*)'|"([^"]*)"|`([^`]*)`/g;
// Numbers, dates, times and accession-like tokens: anything that starts with a digit and continues with digits/separators
const unquotedTypedValue = /(Invalid \w+ value: )(.+?)( for field )/g;
const numericValue = /\b\d[\d.:/T-]*/g;

/**
 * Turns "Metadata field host:'humna' - not in list of accepted options." into
 * template "Metadata field host:'…' - not in list of accepted options." and values ["humna"].
 */
export function messageTemplate(message: string): { template: string; values: string[] } {
    const values: string[] = [];
    let template = message.replace(quotedValue, (match, single?: string, double?: string, backtick?: string) => {
        values.push(single ?? double ?? backtick ?? '');
        const quote = match[0];
        return `${quote}${PLACEHOLDER}${quote}`;
    });
    // "Invalid int value: 46.5 for field depth." names the value unquoted
    template = template.replace(unquotedTypedValue, (_match, prefix: string, value: string, suffix: string) => {
        values.push(value);
        return `${prefix}${PLACEHOLDER}${suffix}`;
    });
    template = template.replace(numericValue, (match) => {
        values.push(match.replace(/[.:/-]+$/, ''));
        return PLACEHOLDER;
    });
    return { template: template.trim(), values };
}

function annotationFields(annotation: ProcessingAnnotation): string[] {
    const unprocessed = annotation.unprocessedFields.map((field) => field.name);
    const names = unprocessed.length > 0 ? unprocessed : annotation.processedFields.map((field) => field.name);
    return [...new Set(names)].sort();
}

type MutableGroup<E> = Omit<IssueGroup<E>, 'entries' | 'valueCounts'> & {
    entries: Map<string, E>;
    valueEntries: Map<string, Set<string>>;
    suggestions: Map<string, string>;
};

/**
 * Groups issues by severity, affected fields and message template. The grouping key is the same for the review page
 * and the submission preflight, so that the same problem looks the same before and after upload.
 * Groups are sorted errors first, then by the number of affected entries.
 */
export function groupIssues<E>(items: Iterable<IssueItem<E>>, entryKeyOf: (entry: E) => string): IssueGroup<E>[] {
    const groups = new Map<string, MutableGroup<E>>();

    for (const item of items) {
        const fields = [...new Set(item.fields)].sort();
        const { template, values: valuesInMessage } = messageTemplate(item.message);
        const key = `${item.severity}|${fields.join(',')}|${template}`;
        let group = groups.get(key);
        if (group === undefined) {
            group = {
                key,
                severity: item.severity,
                fields,
                template,
                exampleMessage: item.message,
                hint: item.hint,
                entries: new Map(),
                valueEntries: new Map(),
                suggestions: new Map(),
            };
            groups.set(key, group);
        }
        group.hint ??= item.hint;
        const entryKey = entryKeyOf(item.entry);
        group.entries.set(entryKey, item.entry);
        for (const value of item.values ?? valuesInMessage) {
            const entriesWithValue = group.valueEntries.get(value) ?? new Set<string>();
            entriesWithValue.add(entryKey);
            group.valueEntries.set(value, entriesWithValue);
        }
        for (const [value, suggestion] of Object.entries(item.suggestions ?? {})) {
            group.suggestions.set(value, suggestion);
        }
    }

    return [...groups.values()]
        .map(({ entries, valueEntries, suggestions, hint, ...rest }) => ({
            ...rest,
            ...(hint === undefined ? {} : { hint }),
            entries: [...entries.values()],
            valueCounts: [...valueEntries.entries()]
                .map(([value, entryKeys]) => {
                    const suggestion = suggestions.get(value);
                    return { value, count: entryKeys.size, ...(suggestion === undefined ? {} : { suggestion }) };
                })
                .sort((a, b) => b.count - a.count || a.value.localeCompare(b.value)),
        }))
        .sort(
            (a, b) =>
                (a.severity === b.severity ? 0 : a.severity === 'error' ? -1 : 1) ||
                b.entries.length - a.entries.length ||
                a.template.localeCompare(b.template),
        );
}

/** Groups the errors and warnings that preprocessing reported for many sequence entries, see {@link groupIssues}. */
export function groupProcessingIssues(sequenceEntries: SequenceEntryStatus[]): IssueGroup[] {
    function* items(): Generator<IssueItem<IssueGroupEntry>> {
        for (const entry of sequenceEntries) {
            const groupEntry = { accession: entry.accession, version: entry.version, submissionId: entry.submissionId };
            for (const error of entry.reviewData?.errors ?? []) {
                yield { entry: groupEntry, severity: 'error', fields: annotationFields(error), message: error.message };
            }
            for (const warning of entry.reviewData?.warnings ?? []) {
                yield {
                    entry: groupEntry,
                    severity: 'warning',
                    fields: annotationFields(warning),
                    message: warning.message,
                };
            }
        }
    }
    return groupIssues(items(), (entry) => `${entry.accession}.${entry.version}`);
}

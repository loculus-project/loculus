import type { ProcessingAnnotation, SequenceEntryStatus } from '../../types/backend.ts';

export type IssueSeverity = 'error' | 'warning';

export type IssueGroupEntry = {
    accession: string;
    version: number;
    submissionId: string;
};

export type IssueGroup = {
    key: string;
    severity: IssueSeverity;
    /** Input metadata fields the annotation points at (falls back to processed fields). */
    fields: string[];
    /** The message with values replaced by `…`, so that messages differing only in values group together. */
    template: string;
    exampleMessage: string;
    entries: IssueGroupEntry[];
    /** Values found in the messages of this group (quoted strings or numbers), with entry counts. */
    valueCounts: { value: string; count: number }[];
};

const PLACEHOLDER = '…';

const quotedValue = /'([^']*)'|"([^"]*)"|`([^`]*)`/g;
// Numbers, dates, times and accession-like tokens: anything that starts with a digit and continues with digits/separators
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

type MutableGroup = Omit<IssueGroup, 'entries' | 'valueCounts'> & {
    entries: Map<string, IssueGroupEntry>;
    valueEntries: Map<string, Set<string>>;
};

/**
 * Groups the errors and warnings of many sequence entries by severity, affected fields and message template.
 * Groups are sorted errors first, then by the number of affected entries.
 */
export function groupProcessingIssues(sequenceEntries: SequenceEntryStatus[]): IssueGroup[] {
    const groups = new Map<string, MutableGroup>();

    const add = (entry: SequenceEntryStatus, severity: IssueSeverity, annotation: ProcessingAnnotation) => {
        const fields = annotationFields(annotation);
        const { template, values } = messageTemplate(annotation.message);
        const key = `${severity}|${fields.join(',')}|${template}`;
        let group = groups.get(key);
        if (group === undefined) {
            group = {
                key,
                severity,
                fields,
                template,
                exampleMessage: annotation.message,
                entries: new Map(),
                valueEntries: new Map(),
            };
            groups.set(key, group);
        }
        const entryKey = `${entry.accession}.${entry.version}`;
        group.entries.set(entryKey, {
            accession: entry.accession,
            version: entry.version,
            submissionId: entry.submissionId,
        });
        for (const value of values) {
            const entriesWithValue = group.valueEntries.get(value) ?? new Set<string>();
            entriesWithValue.add(entryKey);
            group.valueEntries.set(value, entriesWithValue);
        }
    };

    for (const entry of sequenceEntries) {
        for (const error of entry.reviewData?.errors ?? []) add(entry, 'error', error);
        for (const warning of entry.reviewData?.warnings ?? []) add(entry, 'warning', warning);
    }

    return [...groups.values()]
        .map(({ entries, valueEntries, ...rest }) => ({
            ...rest,
            entries: [...entries.values()],
            valueCounts: [...valueEntries.entries()]
                .map(([value, entryKeys]) => ({ value, count: entryKeys.size }))
                .sort((a, b) => b.count - a.count || a.value.localeCompare(b.value)),
        }))
        .sort(
            (a, b) =>
                (a.severity === b.severity ? 0 : a.severity === 'error' ? -1 : 1) ||
                b.entries.length - a.entries.length ||
                a.template.localeCompare(b.template),
        );
}

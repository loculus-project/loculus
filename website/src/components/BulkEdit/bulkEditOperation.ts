import type { IssueGroup } from '../ReviewPage/groupProcessingIssues.ts';

/** One edit of one field across many entries, shared by the review page and the submission preflight. */
export type BulkEditOperation =
    | { kind: 'set'; field: string; value: string }
    | {
          kind: 'replace';
          field: string;
          find: string;
          replaceWith: string;
          wholeValue: boolean;
          caseSensitive: boolean;
      }
    | {
          /** Replaces whole values by the suggestions of an issue group, e.g. `13/02/2024` by `2024-02-13`. */
          kind: 'suggestions';
          field: string;
          replacements: Record<string, string>;
      };

function escapeRegExp(text: string) {
    return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Returns the new value of the field, or the old one when the operation does not apply. */
export function applyBulkEdit(current: string | null | undefined, operation: BulkEditOperation): string {
    const value = current ?? '';
    switch (operation.kind) {
        case 'set':
            return operation.value;
        case 'suggestions':
            return Object.prototype.hasOwnProperty.call(operation.replacements, value.trim())
                ? operation.replacements[value.trim()]
                : value;
        case 'replace': {
            if (operation.find === '') {
                return value;
            }
            if (operation.wholeValue) {
                const matches = operation.caseSensitive
                    ? value.trim() === operation.find.trim()
                    : value.trim().toLowerCase() === operation.find.trim().toLowerCase();
                return matches ? operation.replaceWith : value;
            }
            const pattern = new RegExp(escapeRegExp(operation.find), operation.caseSensitive ? 'g' : 'gi');
            return value.replace(pattern, () => operation.replaceWith);
        }
    }
}

export type BulkEditChange<T> = Omit<T, 'value'> & { before: string; after: string };

/** Computes which items would change, from their current values of the edited field. */
export function planBulkEdit<T extends { value: string | null | undefined }>(
    items: T[],
    operation: BulkEditOperation,
): BulkEditChange<T>[] {
    return items.flatMap(({ value, ...rest }) => {
        const before = value ?? '';
        const after = applyBulkEdit(before, operation);
        return after === before ? [] : [{ ...rest, before, after }];
    });
}

export type ChangeSummary = { before: string; after: string; count: number };

/** Distinct before -> after pairs with counts, for a compact preview. */
export function summarizeChanges(changes: { before: string; after: string }[]): ChangeSummary[] {
    const counts = new Map<string, ChangeSummary>();
    for (const { before, after } of changes) {
        const key = JSON.stringify([before, after]);
        const existing = counts.get(key);
        if (existing) existing.count++;
        else counts.set(key, { before, after, count: 1 });
    }
    return [...counts.values()].sort((a, b) => b.count - a.count);
}

export type BulkEditPrefill = {
    field: string | undefined;
    kind: BulkEditOperation['kind'];
    find: string;
    replaceWith: string;
    /** The suggestions of the issue group, by value; empty if it has none. */
    suggestions: Record<string, string>;
};

/** What the bulk edit form starts with when opened from an issue group. */
export function prefillFromIssueGroup<E>(
    group: IssueGroup<E> | undefined,
    editableFieldNames: string[],
): BulkEditPrefill {
    const field = group?.fields
        .filter((name) => editableFieldNames.includes(name))
        // A date annotation can name a derived field too; prefer the one the message mentions
        .sort((a, b) => Number(group.exampleMessage.includes(b)) - Number(group.exampleMessage.includes(a)))[0];
    const suggestions = Object.fromEntries(
        (group?.valueCounts ?? []).flatMap(({ value, suggestion }) =>
            suggestion === undefined ? [] : [[value, suggestion] as const],
        ),
    );
    const firstValue = group?.valueCounts[0];
    if (Object.keys(suggestions).length > 0) {
        return { field, kind: 'suggestions', find: firstValue?.value ?? '', replaceWith: '', suggestions };
    }
    if (group !== undefined && firstValue === undefined) {
        // Nothing to find, e.g. a required value that is empty: set one
        return { field, kind: 'set', find: '', replaceWith: '', suggestions };
    }
    return { field, kind: 'replace', find: firstValue?.value ?? '', replaceWith: '', suggestions };
}

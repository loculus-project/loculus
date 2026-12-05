import {
    type AccessionVersion,
    type EditedSequenceEntryData,
    processedStatus,
    type SequenceEntryToEdit,
} from '../../types/backend.ts';

export type BulkEditOperation =
    | { kind: 'set'; field: string; value: string }
    | {
          kind: 'replace';
          field: string;
          find: string;
          replaceWith: string;
          wholeValue: boolean;
          caseSensitive: boolean;
      };

function escapeRegExp(text: string) {
    return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Returns the new value of the field, or the old one when the operation does not apply. */
export function applyBulkEdit(current: string | null | undefined, operation: BulkEditOperation): string {
    const value = current ?? '';
    if (operation.kind === 'set') {
        return operation.value;
    }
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

export type BulkEditChange = AccessionVersion & { before: string; after: string };

/** Computes which entries would change, from their submitted values of the edited field. */
export function planBulkEdit(
    submittedValues: (AccessionVersion & { value: string | null | undefined })[],
    operation: BulkEditOperation,
): BulkEditChange[] {
    return submittedValues.flatMap(({ accession, version, value }) => {
        const before = value ?? '';
        const after = applyBulkEdit(before, operation);
        return after === before ? [] : [{ accession, version, before, after }];
    });
}

/** Distinct before -> after pairs with counts, for a compact preview. */
export function summarizeChanges(changes: BulkEditChange[]): { before: string; after: string; count: number }[] {
    const counts = new Map<string, { before: string; after: string; count: number }>();
    for (const { before, after } of changes) {
        const key = JSON.stringify([before, after]);
        const existing = counts.get(key);
        if (existing) existing.count++;
        else counts.set(key, { before, after, count: 1 });
    }
    return [...counts.values()].sort((a, b) => b.count - a.count);
}

export type BulkEditFailure = AccessionVersion & { message: string };

export type BulkEditResult = {
    edited: AccessionVersion[];
    skipped: AccessionVersion[];
    failed: BulkEditFailure[];
};

type BulkEditClient = {
    getDataToEdit: (accessionVersion: AccessionVersion) => Promise<SequenceEntryToEdit>;
    submitEditedData: (data: EditedSequenceEntryData) => Promise<unknown>;
};

/**
 * Applies the operation to each entry through the existing single-entry edit endpoints
 * (get-data-to-edit, then submit-edited-data with the sequences and files unchanged).
 * Entries that are no longer PROCESSED, or whose current value would not change, are skipped.
 */
export async function runBulkEdit(
    targets: AccessionVersion[],
    operation: BulkEditOperation,
    client: BulkEditClient,
    { concurrency = 4, onProgress }: { concurrency?: number; onProgress?: (done: number, total: number) => void } = {},
): Promise<BulkEditResult> {
    const result: BulkEditResult = { edited: [], skipped: [], failed: [] };
    let next = 0;
    let done = 0;

    const editOne = async (target: AccessionVersion) => {
        const accessionVersion = { accession: target.accession, version: target.version };
        try {
            const entry = await client.getDataToEdit(accessionVersion);
            const metadata = entry.submittedData.metadata;
            const after = applyBulkEdit(metadata[operation.field], operation);
            if (entry.status !== processedStatus || after === (metadata[operation.field] ?? '')) {
                result.skipped.push(accessionVersion);
                return;
            }
            await client.submitEditedData({
                ...accessionVersion,
                data: {
                    metadata: { ...metadata, [operation.field]: after },
                    unalignedNucleotideSequences: entry.submittedData.unalignedNucleotideSequences,
                    files: entry.submittedData.files,
                },
            });
            result.edited.push(accessionVersion);
        } catch (error) {
            result.failed.push({
                ...accessionVersion,
                message: error instanceof Error ? error.message : String(error),
            });
        }
    };

    const worker = async () => {
        while (next < targets.length) {
            const target = targets[next++];
            await editOne(target);
            done++;
            onProgress?.(done, targets.length);
        }
    };

    await Promise.all(Array.from({ length: Math.min(concurrency, targets.length) }, worker));
    return result;
}

/** Parses the NDJSON of get-submitted-metadata into one value of `field` per accession version. */
export function parseSubmittedMetadataNdjson(
    ndjson: string,
    field: string,
): (AccessionVersion & { value: string | null | undefined })[] {
    return ndjson
        .split('\n')
        .filter((line) => line.trim() !== '')
        .flatMap((line) => {
            const record = JSON.parse(line) as {
                accession: string;
                version: number;
                isRevocation: boolean;
                submittedMetadata: Record<string, string | null> | null;
            };
            if (record.isRevocation || record.submittedMetadata === null) return [];
            return [{ accession: record.accession, version: record.version, value: record.submittedMetadata[field] }];
        });
}

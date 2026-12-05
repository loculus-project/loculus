import {
    type AccessionVersion,
    type EditedSequenceEntryData,
    processedStatus,
    type SequenceEntryToEdit,
} from '../../types/backend.ts';
import { applyBulkEdit, type BulkEditOperation } from '../BulkEdit/bulkEditOperation.ts';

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

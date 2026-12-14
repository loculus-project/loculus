import type { NextcladeDatasetInfo } from './types.ts';
import {
    NEXTCLADE_DATASET_NAME_FIELD,
    NEXTCLADE_DATASET_SERVER_FIELD,
    NEXTCLADE_DATASET_TAG_FIELD,
} from '../../settings.ts';
import type { ReferenceGenomesInfo } from '../../types/referencesGenomes.ts';
import { getReferenceIdentifier } from '../../utils/referenceSelection.ts';

export function getNextcladeDatasets(
    referenceGenomesInfo: ReferenceGenomesInfo,
    details: Record<string, unknown>,
): NextcladeDatasetInfo[] {
    const segments = Object.keys(referenceGenomesInfo.segmentReferenceGenomes);
    const isMultiSegmented = segments.length > 1;
    const getStringFromDetails = (field: string, segment: string) => {
        const key = getReferenceIdentifier(field, segment, isMultiSegmented);
        const value = details[key];
        return typeof value === 'string' && value.length > 0 ? value : undefined;
    };

    return segments.flatMap((segment) => {
        const name = getStringFromDetails(NEXTCLADE_DATASET_NAME_FIELD, segment);
        if (name === undefined) {
            return [];
        }
        return [
            {
                segment,
                name,
                tag: getStringFromDetails(NEXTCLADE_DATASET_TAG_FIELD, segment),
                server: getStringFromDetails(NEXTCLADE_DATASET_SERVER_FIELD, segment),
            },
        ];
    });
}

export function getNextcladeDatasetUrl({ name, tag, server }: NextcladeDatasetInfo): string | undefined {
    if (server === undefined) {
        return undefined;
    }
    const params = new URLSearchParams([
        ['dataset-server', server],
        ['dataset-name', name],
    ]);
    // Without a tag, Nextclade Web falls back to latest version
    if (tag !== undefined) {
        params.set('dataset-tag', tag);
    }
    return `https://clades.nextstrain.org/?${params.toString()}`;
}

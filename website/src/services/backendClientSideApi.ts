import type { AccessionVersion } from '../types/backend.ts';
import { createAuthorizationHeader } from '../utils/createAuthorizationHeader.ts';

export type GetSubmittedDataRequest = {
    groupId: number;
    accessionVersionsFilter: AccessionVersion[];
};

export type GetSubmittedDataError = {
    status: number;
    statusText: string;
    detail: string;
};

export type GetSubmittedDataResult = { ok: true; blob: Blob } | { ok: false; error: GetSubmittedDataError };

function extractErrorDetail(errorText: string) {
    try {
        const errorJson = JSON.parse(errorText) as { message?: unknown; detail?: unknown };
        if (typeof errorJson.message === 'string') {
            return errorJson.message;
        }
        if (typeof errorJson.detail === 'string') {
            return errorJson.detail;
        }
    } catch {
        return errorText;
    }

    return errorText;
}

export async function getSubmittedData(
    backendUrl: string,
    organism: string,
    accessToken: string,
    request: GetSubmittedDataRequest,
): Promise<GetSubmittedDataResult> {
    const url = `${backendUrl}/${organism}/get-submitted-data`;

    const response = await fetch(url, {
        method: 'POST',
        headers: {
            ...createAuthorizationHeader(accessToken),
            'Content-Type': 'application/json', // eslint-disable-line @typescript-eslint/naming-convention
        },
        body: JSON.stringify(request),
    });

    if (!response.ok) {
        const errorText = await response.text();
        return {
            ok: false,
            error: {
                status: response.status,
                statusText: response.statusText,
                detail: extractErrorDetail(errorText),
            },
        };
    }

    const blob = await response.blob();
    return { ok: true, blob };
}

export type BackendCallResult<T> = { ok: true; value: T } | { ok: false; error: GetSubmittedDataError };

async function toError(response: Response): Promise<{ ok: false; error: GetSubmittedDataError }> {
    return {
        ok: false,
        error: {
            status: response.status,
            statusText: response.statusText,
            detail: extractErrorDetail(await response.text()),
        },
    };
}

export type SubmittedValues = {
    accession: string;
    version: number;
    values: Record<string, string | null>;
};

/** The submitted (pre-processing) values of `fields` (all fields if undefined) for exactly the given accession versions. */
export async function getSubmittedValues(
    backendUrl: string,
    organism: string,
    accessToken: string,
    fields: string[] | undefined,
    accessionVersions: string[],
): Promise<BackendCallResult<SubmittedValues[]>> {
    const params = new URLSearchParams({ accessionVersionsFilter: accessionVersions.join(',') });
    if (fields !== undefined) {
        params.set('fields', fields.join(','));
    }
    const response = await fetch(`${backendUrl}/${organism}/get-submitted-metadata?${params.toString()}`, {
        headers: createAuthorizationHeader(accessToken),
    });
    if (!response.ok) {
        return toError(response);
    }
    const lines = (await response.text()).split('\n').filter((line) => line.trim() !== '');
    const value = lines.map((line) => {
        const entry = JSON.parse(line) as {
            accession: string;
            version: number;
            submittedMetadata: Record<string, string | null> | null;
        };
        return { accession: entry.accession, version: entry.version, values: entry.submittedMetadata ?? {} };
    });
    return { ok: true, value };
}

/** Creates new versions that change only the patched metadata fields, see the backend's /revise-metadata. */
export async function reviseMetadata(
    backendUrl: string,
    organism: string,
    accessToken: string,
    patchTsv: string,
): Promise<BackendCallResult<AccessionVersion[]>> {
    const body = new FormData();
    body.append('metadataFile', new Blob([patchTsv], { type: 'text/tab-separated-values' }), 'patch.tsv');
    const response = await fetch(`${backendUrl}/${organism}/revise-metadata`, {
        method: 'POST',
        headers: createAuthorizationHeader(accessToken),
        body,
    });
    if (!response.ok) {
        return toError(response);
    }
    return { ok: true, value: (await response.json()) as AccessionVersion[] };
}

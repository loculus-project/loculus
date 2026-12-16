import type { APIRequestContext } from '@playwright/test';

/** Registered on first use, so the demo data has one owner separate from the other seed tests. */
export const SEED_USER = {
    username: 'preview-demo-user',
    password: 'preview-demo-user',
    email: 'preview-demo-user@example.com',
    firstName: 'Preview',
    lastName: 'Demo',
    organization: 'Preview Demo Institute',
};

export const SEED_GROUP = {
    name: 'Preview demo group',
    email: 'preview-seed@example.com',
    institution: 'Preview Seed Institute',
    addressLine1: '1 Seed Street',
    city: 'Seed City',
    zipCode: '12345',
    country: 'USA',
};

export const SEED_SEQSET_NAME = 'Preview demo seqset';

/**
 * Derives the backend and Keycloak URLs from the website URL the same way the Helm chart does
 * (`backend-<host>`, `authentication-<host>`); override with SEED_BACKEND_URL / SEED_KEYCLOAK_URL.
 */
export function seedUrls(websiteUrl: string) {
    const url = new URL(websiteUrl);
    const sibling = (prefix: string) => `${url.protocol}//${prefix}-${url.host}`;
    return {
        backend: process.env.SEED_BACKEND_URL ?? sibling('backend'),
        keycloak: process.env.SEED_KEYCLOAK_URL ?? sibling('authentication'),
    };
}

type SequenceEntry = {
    accession: string;
    version: number;
    status: string;
    isRevocation: boolean;
    submissionId: string;
};

/** Read-only view of what the seed group already holds, used to skip steps that ran before. */
export class SeedState {
    private constructor(
        private readonly request: APIRequestContext,
        private readonly backendUrl: string,
        private readonly token: string,
    ) {}

    static async create(request: APIRequestContext, websiteUrl: string): Promise<SeedState> {
        const urls = seedUrls(websiteUrl);
        const response = await request.post(
            `${urls.keycloak}/realms/loculus/protocol/openid-connect/token`,
            {
                form: {
                    grant_type: 'password',
                    client_id: 'backend-client',
                    username: SEED_USER.username,
                    password: SEED_USER.password,
                },
            },
        );
        if (!response.ok()) {
            throw new Error(`Keycloak token request failed: ${response.status()}`);
        }
        const { access_token: token } = (await response.json()) as { access_token: string };
        return new SeedState(request, urls.backend, token);
    }

    async entries(organism: string, groupId: number): Promise<SequenceEntry[]> {
        const response = await this.request.get(`${this.backendUrl}/${organism}/get-sequences`, {
            params: { groupIdsFilter: groupId, size: 1000 },
            headers: { Authorization: `Bearer ${this.token}` },
        });
        if (!response.ok()) {
            throw new Error(`get-sequences for ${organism} failed: ${response.status()}`);
        }
        const body = (await response.json()) as { sequenceEntries: SequenceEntry[] };
        return body.sequenceEntries;
    }

    async hasSubmissionId(organism: string, groupId: number, submissionId: string) {
        const entries = await this.entries(organism, groupId);
        return entries.some((entry) => entry.submissionId === submissionId);
    }

    async latest(organism: string, groupId: number, submissionId: string) {
        const entries = (await this.entries(organism, groupId)).filter(
            (entry) => entry.submissionId === submissionId,
        );
        return entries.sort((a, b) => b.version - a.version)[0];
    }
}

// Used by ZodiosWrapperClient with validate: false, which skips zod transforms, defaults and coercion:
// schemas in this API must not rely on them.

import { makeApi, makeEndpoint } from '@zodios/core';
import z from 'zod';

import { authorizationHeader, notAuthorizedError } from './commonApiTypes.ts';
import { authorProfile, seqSets, seqSetRecords, seqSetCitations, sequenceCitations } from '../types/seqSetCitation.ts';

const getSeqSetsOfUserEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-seqsets-of-user',
    alias: 'getSeqSetsOfUser',
    parameters: [authorizationHeader],
    response: seqSets,
    errors: [notAuthorizedError],
});

const getSeqSetCitationsEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-seqset-citations?seqSetId=:seqSetId&version=:version',
    alias: 'getSeqSetCitations',
    response: seqSetCitations,
    errors: [notAuthorizedError],
});

const getSequenceCitationsEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-sequence-citations?accession=:accession',
    parameters: [
        {
            name: 'version',
            type: 'Query',
            schema: z.number().optional(),
        },
    ],
    alias: 'getSequenceCitations',
    response: sequenceCitations,
    errors: [notAuthorizedError],
});

const getSeqSetEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-seqset?seqSetId=:seqSetId&version=:version',
    alias: 'getSeqSet',
    response: seqSets,
    errors: [notAuthorizedError],
});

const getSeqSetVersionsEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-seqset?seqSetId=:seqSetId',
    alias: 'getSeqSetVersions',
    response: seqSets,
    errors: [notAuthorizedError],
});

const getSeqSetRecordsEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-seqset-records?seqSetId=:seqSetId&version=:version',
    alias: 'getSeqSetRecords',
    response: seqSetRecords,
    errors: [notAuthorizedError],
});

const validateSeqSetRecords = makeEndpoint({
    method: 'post',
    path: '/validate-seqset-records',
    alias: 'validateSeqSetRecords',
    parameters: [
        authorizationHeader,
        {
            name: 'data',
            type: 'Body',
            schema: z
                .array(
                    z.object({
                        accession: z.string().optional(),
                        type: z.string().optional(),
                        isFocal: z.boolean(),
                    }),
                )
                .optional(),
        },
    ],
    // The backend answers 200 with an empty body when the records are valid and an error otherwise.
    response: z.unknown(),
    errors: [notAuthorizedError],
});

const createSeqSetEndpoint = makeEndpoint({
    method: 'post',
    path: '/create-seqset',
    alias: 'createSeqSet',
    parameters: [
        authorizationHeader,
        {
            name: 'data',
            type: 'Body',
            schema: z.object({
                name: z.string(),
                description: z.string().optional(),
                records: z.array(
                    z.object({
                        accession: z.string(),
                        type: z.string(),
                        isFocal: z.boolean(),
                    }),
                ),
            }),
        },
    ],
    response: z.object({
        seqSetId: z.string(),
        seqSetVersion: z.number(),
    }),
    errors: [notAuthorizedError],
});

const createSeqSetDOIEndpoint = makeEndpoint({
    method: 'post',
    path: '/create-seqset-doi?seqSetId=:seqSetId&version=:seqSetVersion',
    alias: 'createSeqSetDOI',
    parameters: [authorizationHeader],
    response: z.object({
        seqSetId: z.string(),
        seqSetVersion: z.number(),
    }),
    errors: [notAuthorizedError],
});

const updateSeqSetEndpoint = makeEndpoint({
    method: 'put',
    path: '/update-seqset',
    alias: 'updateSeqSet',
    parameters: [
        authorizationHeader,
        {
            name: 'data',
            type: 'Body',
            schema: z.object({
                seqSetId: z.string(),
                name: z.string(),
                description: z.string().optional(),
                records: z
                    .array(
                        z.object({
                            accession: z.string(),
                            type: z.string(),
                            isFocal: z.boolean(),
                        }),
                    )
                    .optional(),
            }),
        },
    ],
    response: z.object({
        seqSetId: z.string(),
        seqSetVersion: z.number(),
    }),
    errors: [notAuthorizedError],
});

const deleteSeqSetEndpoint = makeEndpoint({
    method: 'delete',
    path: '/delete-seqset?seqSetId=:seqSetId&version=:seqSetVersion',
    alias: 'deleteSeqSet',
    parameters: [authorizationHeader],
    response: z.never(),
    errors: [notAuthorizedError],
});

const getAuthorEndpoint = makeEndpoint({
    method: 'get',
    path: '/get-author?username=:username',
    alias: 'getAuthor',
    response: authorProfile,
    errors: [notAuthorizedError],
});

export const seqSetCitationApi = makeApi([
    getSeqSetsOfUserEndpoint,
    getSeqSetCitationsEndpoint,
    getSequenceCitationsEndpoint,
    getSeqSetEndpoint,
    getSeqSetVersionsEndpoint,
    getSeqSetRecordsEndpoint,
    validateSeqSetRecords,
    createSeqSetEndpoint,
    createSeqSetDOIEndpoint,
    updateSeqSetEndpoint,
    deleteSeqSetEndpoint,
    getAuthorEndpoint,
]);

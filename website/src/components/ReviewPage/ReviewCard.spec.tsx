import { render, screen } from '@testing-library/react';
import { describe, expect, test } from 'vitest';

import { Errors } from './ReviewCard.tsx';
import type { ProcessingAnnotation, ProcessingAnnotationSourceType } from '../../types/backend.ts';

describe('Errors', () => {
    test('should show the submitted column next to the display name', () => {
        const error = (
            from: string[],
            to: string,
            type: ProcessingAnnotationSourceType = 'Metadata',
        ): ProcessingAnnotation => ({
            unprocessedFields: from.map((name) => ({ name, type })),
            processedFields: [{ name: to, type }],
            message: 'message',
        });
        render(
            <Errors
                accession='LOC_1'
                metadataDisplayNames={
                    new Map([
                        ['date', 'Collection date'],
                        ['hostTaxonId', 'Host species'],
                        ['displayName', 'Display name'],
                        ['authors', 'Authors'],
                    ])
                }
                errors={[
                    error(['date'], 'date'),
                    error(['date', 'releaseDate'], 'date'),
                    error(['host'], 'hostTaxonId'),
                    error(['country', 'date'], 'displayName'),
                    error(['authors'], 'authors'),
                    error(['reads.fastq.gz'], 'reads.fastq.gz', 'File'),
                ]}
            />,
        );

        expect(screen.getAllByTestId('processing-error').map((element) => element.textContent)).toEqual([
            'Error: Collection date (date): message',
            'Error: Collection date (date): message',
            'Error: Host species (host): message',
            'Error: Display name: message',
            'Error: Authors: message',
            'Error: reads.fastq.gz: message',
        ]);
    });
});

import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import CustomDisplayComponent, { FileListComponent } from './DataTableEntryValue';
import type { TableDataEntry } from './types';
import type { ReferenceGenomesInfo } from '../../types/referencesGenomes';

const makeData = (jsonValue: object, overrides: Partial<TableDataEntry> = {}): TableDataEntry => ({
    label: 'Test Field',
    name: 'testField',
    value: JSON.stringify(jsonValue),
    header: 'Test Header',
    type: { kind: 'metadata', metadataType: 'string' },
    customDisplay: { type: 'variantReference' },
    ...overrides,
});

const renderVariantReference = (jsonValue: object, referenceGenomesInfo: ReferenceGenomesInfo) =>
    render(
        <CustomDisplayComponent
            data={makeData(jsonValue)}
            dataUseTermsHistory={[]}
            referenceGenomesInfo={referenceGenomesInfo}
        />,
    );

const singleSegInfo: ReferenceGenomesInfo = {
    segmentReferenceGenomes: {
        main: {
            refA: { lapisName: 'main', insdcAccessionFull: null, genes: [], displayName: 'Reference A' },
            refB: { lapisName: 'main-refB', insdcAccessionFull: null, genes: [], displayName: 'Reference B' },
        },
    },
    segmentDisplayNames: { main: 'Main Segment' },
    isMultiSegmented: false,
    useLapisMultiSegmentedEndpoint: false,
};

describe('VariantReferenceComponent', () => {
    it('shows the reference displayName when not a variant', () => {
        renderVariantReference(
            [
                { name: 'reference_main', value: 'refA' },
                { name: 'variant_main', value: 'false' },
            ],
            singleSegInfo,
        );

        expect(screen.getByText('Reference A')).toBeInTheDocument();
        expect(screen.queryByText(/variant/)).not.toBeInTheDocument();
    });

    it('appends "(variant)" when variant is true', () => {
        renderVariantReference(
            [
                { name: 'reference_main', value: 'refA' },
                { name: 'variant_main', value: 'true' },
            ],
            singleSegInfo,
        );

        expect(screen.getByText('Reference A (variant)')).toBeInTheDocument();
    });

    it('shows "N/A" when no matching reference entry is present', () => {
        renderVariantReference([], singleSegInfo);

        expect(screen.getByText('N/A')).toBeInTheDocument();
    });

    it('falls back to the raw reference name when no displayName is configured', () => {
        const infoWithoutDisplayName: ReferenceGenomesInfo = {
            segmentReferenceGenomes: {
                main: {
                    refA: { lapisName: 'main', insdcAccessionFull: null, genes: [] },
                },
            },
            segmentDisplayNames: {},
            isMultiSegmented: false,
            useLapisMultiSegmentedEndpoint: false,
        };

        renderVariantReference([{ name: 'reference_main', value: 'refA' }], infoWithoutDisplayName);

        expect(screen.getByText('refA')).toBeInTheDocument();
    });

    it('treats absent variant entry as non-variant', () => {
        renderVariantReference([{ name: 'reference_main', value: 'refA' }], singleSegInfo);

        expect(screen.getByText('Reference A')).toBeInTheDocument();
        expect(screen.queryByText(/variant/)).not.toBeInTheDocument();
    });
});

describe('FileListComponent', () => {
    const FILE_URL = 'https://files.example.com/raw_reads.fastq.gz';
    const files = JSON.stringify([{ fileId: 'file-1', name: 'raw_reads.fastq.gz', url: FILE_URL }]);
    const assign = vi.fn();

    beforeEach(() => {
        vi.stubGlobal('location', { assign });
        vi.stubGlobal(
            'fetch',
            vi.fn(() => Promise.resolve(new Response(null, { headers: [['Content-Length', '1000']] }))),
        );
    });

    afterEach(() => {
        vi.unstubAllGlobals();
        assign.mockReset();
    });

    it('downloads open-use files without a confirmation dialog', async () => {
        render(<FileListComponent jsonString={files} />);

        await userEvent.click(screen.getByRole('link', { name: 'raw_reads.fastq.gz' }));

        expect(screen.queryByText(/Restricted Use Terms/)).not.toBeInTheDocument();
        expect(assign).not.toHaveBeenCalled();
    });

    it('asks for agreement to the Restricted Use Terms before downloading restricted files', async () => {
        render(<FileListComponent jsonString={files} isRestricted />);

        await userEvent.click(screen.getByRole('link', { name: 'raw_reads.fastq.gz' }));

        expect(screen.getByText(/By downloading it, you agree to follow the/)).toBeVisible();
        expect(assign).not.toHaveBeenCalled();

        await userEvent.click(screen.getByRole('button', { name: 'I agree, download' }));

        expect(assign).toHaveBeenCalledWith(FILE_URL);
    });

    it('does not download restricted files when the dialog is cancelled', async () => {
        render(<FileListComponent jsonString={files} isRestricted />);

        await userEvent.click(screen.getByRole('link', { name: 'raw_reads.fastq.gz' }));
        await userEvent.click(screen.getByRole('button', { name: 'Cancel' }));

        expect(assign).not.toHaveBeenCalled();
    });
});

describe('CommaSeparatedLinks', () => {
    const renderCommaSeparatedLinks = (value: string) =>
        render(
            <CustomDisplayComponent
                data={makeData(
                    {},
                    {
                        value,
                        customDisplay: {
                            type: 'commaSeparatedLinks',
                            url: 'https://www.ncbi.nlm.nih.gov/sra/?term=__value__',
                        },
                    },
                )}
                dataUseTermsHistory={[]}
                referenceGenomesInfo={singleSegInfo}
            />,
        );

    it('renders one link per comma-separated accession', () => {
        renderCommaSeparatedLinks('ERR9912327, ERR9814353');

        const links = screen.getAllByRole('link');
        expect(links).toHaveLength(2);
        expect(links[0]).toHaveTextContent('ERR9912327');
        expect(links[0]).toHaveAttribute('href', 'https://www.ncbi.nlm.nih.gov/sra/?term=ERR9912327');
        expect(links[1]).toHaveTextContent('ERR9814353');
        expect(links[1]).toHaveAttribute('href', 'https://www.ncbi.nlm.nih.gov/sra/?term=ERR9814353');
    });

    it('renders a single link for a single accession', () => {
        renderCommaSeparatedLinks('ERR17356121');

        const link = screen.getByRole('link');
        expect(link).toHaveTextContent('ERR17356121');
        expect(link).toHaveAttribute('href', 'https://www.ncbi.nlm.nih.gov/sra/?term=ERR17356121');
    });
});

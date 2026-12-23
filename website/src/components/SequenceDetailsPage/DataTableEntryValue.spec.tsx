import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import CustomDisplayComponent from './DataTableEntryValue';
import { COLORS } from './MutationBadge';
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

describe('QcStatus', () => {
    const renderQcStatus = (value: string) =>
        render(
            <CustomDisplayComponent
                data={makeData({}, { value, customDisplay: { type: 'qcStatus' } })}
                dataUseTermsHistory={[]}
                referenceGenomesInfo={singleSegInfo}
            />,
        );

    it.each([
        ['good', COLORS.T],
        ['mediocre', COLORS.L],
        ['bad', COLORS.N],
    ])('shows "%s" in its colour', (status, backgroundColor) => {
        renderQcStatus(status);

        expect(screen.getByText(status)).toHaveStyle({ backgroundColor });
    });

    it('shows an unknown status without a status colour', () => {
        renderQcStatus('excellent');

        expect(screen.getByText('excellent').style.backgroundColor).toBe('');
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

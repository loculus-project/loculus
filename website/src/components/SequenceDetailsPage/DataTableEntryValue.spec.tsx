import { render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import CustomDisplayComponent from './DataTableEntryValue';
import type { TableDataEntry } from './types';
import { fileLinkOut, type FileLinkOut } from '../../types/config';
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
    beforeEach(() => {
        // FileSizeComponent fetches each file's size; leave it pending so no request is made
        vi.stubGlobal(
            'fetch',
            vi.fn(() => new Promise(() => {})),
        );
        return () => vi.unstubAllGlobals();
    });

    const fileUrl = (name: string) => `https://example.com/seq/LOC_1.1/rawReads/${name}`;
    const fileEntry = (name: string) => ({ fileId: `FILE_${name}`, name, url: fileUrl(name) });
    const fastqRegex = '\\.f(ast)?q(\\.gz)?$';

    const renderFileList = (fileLinkOuts: FileLinkOut[] | undefined, fileNames: string[]) =>
        render(
            <CustomDisplayComponent
                data={makeData(fileNames.map(fileEntry), { customDisplay: { type: 'fileList' }, fileLinkOuts })}
                dataUseTermsHistory={[]}
                referenceGenomesInfo={singleSegInfo}
            />,
        );

    const linkHrefs = (name: string) =>
        screen.queryAllByRole('link', { name }).map((link) => link.getAttribute('href'));

    it('shows per-file linkOuts next to each file whose name matches the regex', () => {
        renderFileList(
            [{ name: 'View reads', regex: fastqRegex, url: 'https://tool.example.com/?url=__url__&name=__name__' }],
            ['a_R1.fastq.gz', 'notes.txt', 'a_R2.fastq.gz'],
        );

        expect(linkHrefs('View reads')).toEqual([
            `https://tool.example.com/?url=${encodeURIComponent(fileUrl('a_R1.fastq.gz'))}&name=a_R1.fastq.gz`,
            `https://tool.example.com/?url=${encodeURIComponent(fileUrl('a_R2.fastq.gz'))}&name=a_R2.fastq.gz`,
        ]);
        expect(screen.getByRole('link', { name: 'notes.txt' })).toBeInTheDocument();
    });

    const deeperSeqLinkOuts: FileLinkOut[] = [
        {
            name: 'Paired',
            regex: fastqRegex,
            per: 'entry',
            numberOfFiles: 2,
            url: 'https://tool.example.com/?url=__url1__&url2=__url2__',
        },
        {
            name: 'Single',
            regex: fastqRegex,
            per: 'entry',
            numberOfFiles: 1,
            url: 'https://tool.example.com/?url=__url1__',
        },
    ];

    it('shows one per-entry link for all matching files, sorted by name', () => {
        renderFileList(deeperSeqLinkOuts, ['a_R2.fastq.gz', 'notes.txt', 'a_R1.fastq.gz']);

        expect(linkHrefs('Paired')).toEqual([
            `https://tool.example.com/?url=${encodeURIComponent(fileUrl('a_R1.fastq.gz'))}&url2=${encodeURIComponent(fileUrl('a_R2.fastq.gz'))}`,
        ]);
        expect(linkHrefs('Single')).toEqual([]);
    });

    it('only shows per-entry links whose numberOfFiles matches the number of matching files', () => {
        renderFileList(deeperSeqLinkOuts, ['b.fastq.gz', 'notes.txt']);

        expect(linkHrefs('Single')).toEqual([
            `https://tool.example.com/?url=${encodeURIComponent(fileUrl('b.fastq.gz'))}`,
        ]);
        expect(linkHrefs('Paired')).toEqual([]);
    });

    it('shows a per-entry link without numberOfFiles for any number of matching files', () => {
        renderFileList(
            [{ name: 'All', regex: fastqRegex, per: 'entry', url: 'https://tool.example.com/?a=__url1__&b=__name2__' }],
            ['x.fq', 'y.fq', 'z.fq'],
        );

        expect(linkHrefs('All')).toEqual([`https://tool.example.com/?a=${encodeURIComponent(fileUrl('x.fq'))}&b=y.fq`]);
    });

    it('shows no linkOuts when none are configured', () => {
        renderFileList(undefined, ['a_R1.fastq.gz', 'notes.txt']);

        expect(screen.getAllByRole('link')).toHaveLength(2);
    });
});

describe('fileLinkOut config', () => {
    it('rejects numberOfFiles for per-file linkOuts', () => {
        const linkOut = { name: 'x', regex: '.*', url: 'https://x', numberOfFiles: 2 };
        expect(fileLinkOut.safeParse(linkOut).success).toBe(false);
        expect(fileLinkOut.safeParse({ ...linkOut, per: 'entry' }).success).toBe(true);
    });

    it('rejects invalid regexes', () => {
        expect(fileLinkOut.safeParse({ name: 'x', regex: '(', url: 'https://x' }).success).toBe(false);
    });
});

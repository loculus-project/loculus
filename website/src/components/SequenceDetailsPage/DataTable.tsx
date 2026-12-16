import React from 'react';

import { AuthorList } from './AuthorList';
import DataTableEntry from './DataTableEntry';
import { type DataTableData } from './getDataTableData';
import { getNextcladeDatasetUrl } from './getNextcladeDatasets';
import { type NextcladeDatasetInfo, type TableDataEntry } from './types';
import { type DataUseTermsHistoryEntry } from '../../types/backend';
import { DEFAULT_AA_MUTATION_DETAILS_HEADER, DEFAULT_NUC_MUTATION_DETAILS_HEADER } from '../../types/config';
import { type ReferenceAccession, type ReferenceGenomesInfo } from '../../types/referencesGenomes';
import type { SequenceCitation } from '../../types/seqSetCitation';
import { deduplicateSemicolonSeparated } from '../../utils/deduplicateSemicolonSeparated';
import {
    getInsdcAccessionsFromSegmentReferences,
    type SegmentReferenceSelections,
} from '../../utils/sequenceTypeHelpers';
import CitationList from '../SeqSetCitations/CitationList';
import { HoverTooltip } from '../common/HoverTooltip';
import AkarInfo from '~icons/ri/information-line';

interface Props {
    dataTableData: DataTableData;
    dataUseTermsHistory: DataUseTermsHistoryEntry[];
    referenceGenomesInfo: ReferenceGenomesInfo;
    segmentReferences?: SegmentReferenceSelections;
    nextcladeDatasets?: NextcladeDatasetInfo[];
    sequenceCitations?: SequenceCitation[];
    isRestricted?: boolean;
}

const ReferenceDisplay = ({ reference }: { reference: ReferenceAccession[] }) => {
    const refLength = reference.length;
    return reference.map((ref, index) => (
        <React.Fragment key={index}>
            <a
                className='underline hover:text-primary-500'
                target='_blank'
                href={`https://www.ncbi.nlm.nih.gov/nuccore/${ref.insdcAccessionFull}`}
            >
                {ref.insdcAccessionFull}
            </a>
            {index < refLength - 2 ? ', ' : index === refLength - 2 ? ' & ' : ''}
        </React.Fragment>
    ));
};

const NextcladeDatasetDisplay = ({
    datasets,
    showSegment,
}: {
    datasets: NextcladeDatasetInfo[];
    showSegment: boolean;
}) =>
    datasets.map((dataset) => {
        const label = showSegment ? dataset.segment : dataset.name.split('/').pop();
        const tooltip = dataset.tag !== undefined ? `${dataset.name}\nTag: ${dataset.tag}` : dataset.name;
        const description = dataset.tag !== undefined ? `${dataset.name}, tag ${dataset.tag}` : dataset.name;
        const url = getNextcladeDatasetUrl(dataset);
        const className = 'ml-1.5 rounded border border-primary-200 bg-primary-50 px-2 font-semibold text-primary-700';
        return (
            <HoverTooltip key={dataset.segment} content={tooltip}>
                {url !== undefined ? (
                    <a
                        className={`${className} hover:bg-primary-100`}
                        target='_blank'
                        rel='noopener noreferrer'
                        href={url}
                        aria-label={description}
                    >
                        {label} ↗
                    </a>
                ) : (
                    <span className={className}>
                        {label}
                        <span className='sr-only'>{description}</span>
                    </span>
                )}
            </HoverTooltip>
        );
    });

const DataTableComponent: React.FC<Props> = ({
    dataTableData,
    dataUseTermsHistory,
    referenceGenomesInfo,
    segmentReferences,
    nextcladeDatasets,
    sequenceCitations,
    isRestricted = false,
}) => {
    const references = getInsdcAccessionsFromSegmentReferences(referenceGenomesInfo, segmentReferences);
    const hasReferenceAccession = references.filter((item) => item.insdcAccessionFull !== undefined).length > 0;

    const authorSection = dataTableData.table.filter(({ header }) => header.toLowerCase().includes('authors'));
    const generalSections = dataTableData.table.filter(
        ({ header }) =>
            !header.toLowerCase().includes('alignment') &&
            !header.toLowerCase().includes('authors') &&
            header !== DEFAULT_NUC_MUTATION_DETAILS_HEADER &&
            header !== DEFAULT_AA_MUTATION_DETAILS_HEADER,
    );
    const alignmentSections = dataTableData.table.filter(({ header }) => header.toLowerCase().includes('alignment'));
    const mutationSections = dataTableData.table.filter(
        ({ header }) => header === DEFAULT_NUC_MUTATION_DETAILS_HEADER || header === DEFAULT_AA_MUTATION_DETAILS_HEADER,
    );
    const isMultiSegmented = Object.keys(referenceGenomesInfo.segmentReferenceGenomes).length > 1;
    const hasSequenceCitations = sequenceCitations !== undefined && sequenceCitations.length > 0;

    return (
        <div>
            {dataTableData.topmatter.sequenceDisplayName !== undefined && (
                <div className='pr-6 mb-4 italic'>{dataTableData.topmatter.sequenceDisplayName}</div>
            )}
            {dataTableData.topmatter.authors !== undefined && dataTableData.topmatter.authors.length > 0 && (
                <div className='pr-6 mb-4'>
                    <AuthorList authors={dataTableData.topmatter.authors} />
                    {authorSection
                        .flatMap(({ rows }) => rows)
                        .map((entry: TableDataEntry, index: number) => (
                            <h4 key={index} className='text-sm text-gray-500 mt-1' title={entry.label}>
                                {typeof entry.value === 'string'
                                    ? deduplicateSemicolonSeparated(entry.value)
                                    : entry.value}
                            </h4>
                        ))}
                </div>
            )}

            {(generalSections.length > 0 || hasSequenceCitations) && (
                <div
                    className='grid gap-x-6'
                    style={{ gridTemplateColumns: 'repeat(auto-fill, minmax(min(100%, 32rem), 1fr))' }}
                >
                    {generalSections.map(({ header, rows }) => (
                        <div key={header} className='p-4 pl-0'>
                            <div className='flex flex-row'>
                                <h1 className='py-2 text-lg font-semibold border-b mr-2'>{header}</h1>
                            </div>
                            <div className='mt-4'>
                                {rows.map((entry: TableDataEntry, index: number) => (
                                    <DataTableEntry
                                        key={index}
                                        data={entry}
                                        dataUseTermsHistory={dataUseTermsHistory}
                                        referenceGenomesInfo={referenceGenomesInfo}
                                        isRestricted={isRestricted}
                                    />
                                ))}
                            </div>
                        </div>
                    ))}
                    {hasSequenceCitations && (
                        <div className='p-4 pl-0'>
                            <div className='flex flex-row'>
                                <h1 className='py-2 text-lg font-semibold border-b mr-2'>Cited in</h1>
                            </div>
                            <div className='mt-4'>
                                <CitationList
                                    citations={sequenceCitations}
                                    maxDisplayedCitations={3}
                                    modalTitle='Sequence Citations'
                                />
                            </div>
                        </div>
                    )}
                </div>
            )}

            {alignmentSections.length > 0 && <hr className='my-8 border-t-2 border-gray-200' />}

            {alignmentSections.length > 0 && (
                <div>
                    <h2 className='text-xl font-bold mb-2'>Alignment and QC</h2>
                    {nextcladeDatasets !== undefined && nextcladeDatasets.length > 0 && (
                        <p className='text-xs text-gray-500'>
                            <AkarInfo className='inline-block h-4 w-4 mr-1 -mt-0.5' />
                            {isMultiSegmented
                                ? `Computed with Nextclade ${nextcladeDatasets.length > 1 ? 'datasets for segments' : 'dataset for segment'}:`
                                : 'Computed with Nextclade dataset:'}
                            <NextcladeDatasetDisplay datasets={nextcladeDatasets} showSegment={isMultiSegmented} />
                        </p>
                    )}
                </div>
            )}

            {alignmentSections.length > 0 && (
                <div
                    className={alignmentSections.length === 1 ? '' : 'grid gap-x-6'}
                    style={
                        alignmentSections.length === 1
                            ? undefined
                            : { gridTemplateColumns: 'repeat(auto-fill, minmax(min(100%, 20rem), 1fr))' }
                    }
                >
                    {alignmentSections.map(({ header, rows }) => (
                        <div key={header} className='p-4 pl-0'>
                            <div className='flex flex-row'></div>
                            <div className='mt-4'>
                                {rows.map((entry: TableDataEntry, index: number) => (
                                    <DataTableEntry
                                        key={index}
                                        data={entry}
                                        dataUseTermsHistory={dataUseTermsHistory}
                                        referenceGenomesInfo={referenceGenomesInfo}
                                        isRestricted={isRestricted}
                                    />
                                ))}
                            </div>
                        </div>
                    ))}
                </div>
            )}

            {mutationSections.length > 0 && <hr className='my-8 border-t-2 border-gray-200' />}

            {mutationSections.length > 0 && (
                <div
                    className='grid gap-x-6'
                    style={{ gridTemplateColumns: 'repeat(auto-fill, minmax(min(100%, 32rem), 1fr))' }}
                >
                    {mutationSections.map(({ header, rows }) => (
                        <div key={header} className='p-4 pl-0'>
                            <div className='flex flex-row'>
                                <h1 className='py-2 text-lg font-semibold border-b mr-2'>{header}</h1>
                            </div>
                            {hasReferenceAccession &&
                                (header === DEFAULT_NUC_MUTATION_DETAILS_HEADER ||
                                    header === DEFAULT_AA_MUTATION_DETAILS_HEADER) && (
                                    <h2 className='pt-2 text-xs text-gray-500'>
                                        <AkarInfo className='inline-block h-4 w-4 mr-1 -mt-0.5' />
                                        {header === DEFAULT_AA_MUTATION_DETAILS_HEADER
                                            ? 'Substitutions'
                                            : 'Mutations'}{' '}
                                        called relative to the <ReferenceDisplay reference={references} /> reference
                                        {references.length > 1 ? 's' : ''}
                                    </h2>
                                )}
                            <div className='mt-4'>
                                {rows.map((entry: TableDataEntry, index: number) => (
                                    <DataTableEntry
                                        key={index}
                                        data={entry}
                                        dataUseTermsHistory={dataUseTermsHistory}
                                        referenceGenomesInfo={referenceGenomesInfo}
                                        isRestricted={isRestricted}
                                    />
                                ))}
                            </div>
                        </div>
                    ))}
                </div>
            )}
        </div>
    );
};

export default DataTableComponent;

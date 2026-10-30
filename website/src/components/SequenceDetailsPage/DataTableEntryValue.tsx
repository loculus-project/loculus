import React, { useEffect, useState } from 'react';
import sanitizeHtml from 'sanitize-html';

import { DataUseTermsHistoryModal } from './DataUseTermsHistoryModal';
import { LinkWithMenuComponent } from './LinkWithMenuComponent';
import { MutationStringContainers, SubstitutionsContainer, SubstitutionsContainers } from './MutationBadge';
import { PlainValueDisplay } from './PlainValueDisplay.tsx';
import { type TableDataEntry } from './types.ts';
import { type DataUseTermsHistoryEntry } from '../../types/backend.ts';
import type { FileLinkOut, MutationBadgeData } from '../../types/config.ts';
import type { FileEntry } from '../../types/lapis.ts';
import type { ReferenceGenomesInfo } from '../../types/referencesGenomes.ts';
import { getReferenceDisplayNameMap } from '../../utils/sequenceTypeHelpers.ts';

interface Props {
    data: TableDataEntry;
    dataUseTermsHistory: DataUseTermsHistoryEntry[];
    referenceGenomesInfo: ReferenceGenomesInfo;
}

const GroupComponent: React.FC<{ jsonString: string }> = ({ jsonString }) => {
    const values = JSON.parse(jsonString) as TableDataEntry[];
    const groupId = values.find((value) => value.name === 'groupId')?.value;
    const groupName = values.find((value) => value.name === 'groupName')?.value;

    return (
        <a href={`/group/${groupId}`} className='underline'>
            {groupName}
        </a>
    );
};

const HostSpeciesComponent: React.FC<{ jsonString: string }> = ({ jsonString }) => {
    const entries = JSON.parse(jsonString) as TableDataEntry[];

    const hostTaxonId = entries.find((e) => e.name === 'hostTaxonId')?.value.toString();
    const hostNameScientific = entries.find((e) => e.name === 'hostNameScientific')?.value.toString();
    const hostNameCommon = entries.find((e) => e.name === 'hostNameCommon')?.value.toString();

    let displayText: string;
    if (hostNameCommon && hostNameScientific) {
        displayText = `${hostNameCommon} (${hostNameScientific})`;
    } else if (hostNameCommon) {
        displayText = hostNameCommon;
    } else if (hostNameScientific) {
        displayText = hostNameScientific;
    } else if (hostTaxonId) {
        displayText = hostTaxonId;
    } else {
        displayText = '';
    }

    if (hostTaxonId) {
        return (
            <a href={`https://www.ncbi.nlm.nih.gov/taxonomy/${hostTaxonId}`} target='_blank' className='underline'>
                {displayText}
            </a>
        );
    }

    return <>{displayText}</>;
};

const LengthCompletenessComponent: React.FC<{ jsonString: string }> = ({ jsonString }) => {
    const entries = JSON.parse(jsonString) as TableDataEntry[];
    const length = entries.find((e) => e.name.includes('length'))?.value;
    const completeness = entries.find((e) => e.name.includes('completeness'))?.value;

    if (length !== undefined && completeness !== undefined) {
        const completenessPercent = parseFloat((Number(completeness) * 100).toPrecision(3));
        return <>{`${length} (${completenessPercent}%)`}</>;
    }
    return <>{length ?? ''}</>;
};

const GeoLocationComponent: React.FC<{ jsonString: string }> = ({ jsonString }) => {
    const entries = JSON.parse(jsonString) as TableDataEntry[];

    const country = entries.find((e) => e.name === 'geoLocCountry')?.value.toString();
    const admin1 = entries.find((e) => e.name === 'geoLocAdmin1')?.value.toString();
    const admin2 = entries.find((e) => e.name === 'geoLocAdmin2')?.value.toString();

    if (!country) {
        return <>{admin1 ?? admin2 ?? ''}</>;
    }

    const adminParts = [admin2, admin1].filter(Boolean);
    const displayText = adminParts.length > 0 ? `${country} (${adminParts.join(', ')})` : country;

    return <>{displayText}</>;
};

const VariantReferenceComponent: React.FC<{ jsonString: string; referenceGenomesInfo: ReferenceGenomesInfo }> = ({
    jsonString,
    referenceGenomesInfo,
}) => {
    const entries = JSON.parse(jsonString) as TableDataEntry[];

    let variant = false;
    let reference: string | undefined = undefined;
    let referenceDisplayName: string | undefined = undefined;
    for (const segmentName of Object.keys(referenceGenomesInfo.segmentReferenceGenomes)) {
        variant =
            entries
                .find((e) => e.name === 'variant_' + segmentName)
                ?.value.toString()
                .toLowerCase() === 'true';
        reference = entries.find((e) => e.name === 'reference_' + segmentName)?.value.toString();
        if (reference) {
            referenceDisplayName =
                getReferenceDisplayNameMap(referenceGenomesInfo, segmentName).get(reference) ?? segmentName;
            break;
        }
    }

    if (variant) {
        return <>{referenceDisplayName ?? reference ?? 'N/A'} (variant)</>;
    }
    return <>{referenceDisplayName ?? reference ?? 'N/A'}</>;
};

const FileLinkOutLink: React.FC<{ linkOut: FileLinkOut; url: string; title: string }> = ({ linkOut, url, title }) => (
    <a href={url} target='_blank' rel='noopener noreferrer' className='underline text-primary-700' title={title}>
        {linkOut.name}
    </a>
);

const perFileLinkOutUrl = (urlTemplate: string, fileEntry: FileEntry) =>
    urlTemplate
        .replaceAll('__url__', encodeURIComponent(fileEntry.url))
        .replaceAll('__name__', encodeURIComponent(fileEntry.name));

// __url1__, __name1__, __url2__, ... refer to the files in order; missing files are replaced with nothing
const perEntryLinkOutUrl = (urlTemplate: string, fileEntries: FileEntry[]) =>
    urlTemplate.replace(/__(url|name)(\d+)__/g, (_, field: 'url' | 'name', index: string) => {
        const position = Number(index) - 1;
        return position >= 0 && position < fileEntries.length ? encodeURIComponent(fileEntries[position][field]) : '';
    });

const matchingFiles = (linkOut: FileLinkOut, fileEntries: FileEntry[]) => {
    const regex = new RegExp(linkOut.regex);
    return fileEntries.filter((fileEntry) => regex.test(fileEntry.name));
};

export const FileListComponent: React.FC<{ jsonString: string; fileLinkOuts?: FileLinkOut[] }> = ({
    jsonString,
    fileLinkOuts = [],
}) => {
    const fileEntries = JSON.parse(jsonString) as FileEntry[];
    const perFileLinkOuts = fileLinkOuts.filter((linkOut) => linkOut.per !== 'entry');
    const perEntryLinks = fileLinkOuts
        .filter((linkOut) => linkOut.per === 'entry')
        .map((linkOut) => ({
            linkOut,
            files: matchingFiles(linkOut, fileEntries).sort((a, b) => a.name.localeCompare(b.name)),
        }))
        .filter(
            ({ linkOut, files }) =>
                files.length > 0 && (linkOut.numberOfFiles === undefined || files.length === linkOut.numberOfFiles),
        );

    return (
        <>
            <ul>
                {fileEntries.map((fileEntry) => (
                    <li key={fileEntry.fileId}>
                        <a href={fileEntry.url} className='underline mr-2'>
                            {fileEntry.name}
                        </a>
                        <FileSizeComponent url={fileEntry.url} />
                        {perFileLinkOuts
                            .filter((linkOut) => matchingFiles(linkOut, [fileEntry]).length > 0)
                            .map((linkOut, index) => (
                                <span key={index} className='ml-2'>
                                    <FileLinkOutLink
                                        linkOut={linkOut}
                                        url={perFileLinkOutUrl(linkOut.url, fileEntry)}
                                        title={fileEntry.name}
                                    />
                                </span>
                            ))}
                    </li>
                ))}
            </ul>
            {perEntryLinks.length > 0 && (
                <div className='flex flex-wrap gap-x-3'>
                    {perEntryLinks.map(({ linkOut, files }, index) => (
                        <FileLinkOutLink
                            key={index}
                            linkOut={linkOut}
                            url={perEntryLinkOutUrl(linkOut.url, files)}
                            title={files.map((file) => file.name).join(' + ')}
                        />
                    ))}
                </div>
            )}
        </>
    );
};

const FileSizeComponent: React.FC<{ url: string }> = ({ url }) => {
    const [fileSize, setFileSize] = useState<number | null>(null);

    useEffect(() => {
        void fetch(url, { method: 'HEAD', redirect: 'follow' }).then((response) => {
            const contentLength = response.headers.get('Content-Length');
            setFileSize(Number.parseInt(contentLength!));
        });
    }, [url]);

    if (fileSize === null) {
        return <></>;
    }

    return <span className='text-gray-400'>({prettyFormatBytes(fileSize)})</span>;
};

const prettyFormatBytes = (bytes: number): string => {
    if (bytes === 0) {
        return '0 bytes';
    }
    const sizes = ['bytes', 'KB', 'MB', 'GB', 'TB', 'PB'];
    const i = Math.floor(Math.log(bytes) / Math.log(1000));
    return (bytes / 1000 ** i).toFixed() + ' ' + sizes[i];
};

export function parseMutation(input: string): MutationBadgeData | null {
    const regex = /^([a-zA-Z0-9]+):([A-Z*-])(\d+)([A-Z*-])$/;
    const match = regex.exec(input);

    if (!match) return null;

    const [, sequenceName, mutationFrom, position, mutationTo] = match;

    return {
        sequenceName,
        mutationFrom,
        position: Number(position),
        mutationTo,
    };
}

export function parseMutations(input: string): MutationBadgeData[] {
    return input
        .trim()
        .split(/\s+/)
        .map(parseMutation)
        .filter((m): m is MutationBadgeData => m !== null);
}

const CustomDisplayComponent: React.FC<Props> = ({ data, dataUseTermsHistory, referenceGenomesInfo }) => {
    const { value, customDisplay } = data;

    return (
        <div className='min-w-0 whitespace-normal wrap-break-word text-gray-600 break-inside-avoid'>
            <div>
                {!customDisplay && <PlainValueDisplay value={value} />}
                {customDisplay?.type === 'percentage' && typeof value === 'number' && `${(100 * value).toFixed(2)}%`}
                {customDisplay?.type === 'badge' &&
                    (customDisplay.badge === undefined || customDisplay.badge.length == 0 ? (
                        <span className='italic'>N/A</span>
                    ) : (
                        <SubstitutionsContainers values={customDisplay.badge} />
                    ))}
                {customDisplay?.type === 'list' &&
                    (customDisplay.list === undefined || customDisplay.list.length == 0 ? (
                        <span className='italic'>N/A</span>
                    ) : (
                        <MutationStringContainers values={customDisplay.list} />
                    ))}
                {customDisplay?.type === 'generatedBadge' &&
                    typeof value === 'string' &&
                    (() => {
                        const mutations = parseMutations(value);
                        if (mutations.length === 0) return null;
                        return <SubstitutionsContainer values={mutations} />;
                    })()}
                {customDisplay?.type === 'link' && customDisplay.url !== undefined && (
                    <a
                        href={customDisplay.url.replace('__value__', value.toString())}
                        target='_blank'
                        className='underline'
                    >
                        {value}
                    </a>
                )}

                {customDisplay?.type === 'linkWithMenu' && customDisplay.linkMenuItems !== undefined && (
                    <LinkWithMenuComponent value={value} linkMenuItems={customDisplay.linkMenuItems} />
                )}
                {customDisplay?.type === 'htmlTemplate' && customDisplay.html !== undefined && (
                    /* eslint-disable @typescript-eslint/naming-convention */
                    <div
                        dangerouslySetInnerHTML={{ __html: generateCleanHtml(customDisplay.html, value.toString()) }}
                    />
                    /* eslint-enable @typescript-eslint/naming-convention */
                )}
                {customDisplay?.type === 'dataUseTerms' && (
                    <>
                        {value} <DataUseTermsHistoryModal dataUseTermsHistory={dataUseTermsHistory} />
                    </>
                )}
                {customDisplay?.type === 'submittingGroup' && typeof value == 'string' && (
                    <GroupComponent jsonString={value} />
                )}
                {customDisplay?.type === 'hostSpecies' && typeof value == 'string' && (
                    <HostSpeciesComponent jsonString={value} />
                )}
                {customDisplay?.type === 'lengthCompleteness' && typeof value == 'string' && (
                    <LengthCompletenessComponent jsonString={value} />
                )}
                {customDisplay?.type === 'geoLocation' && typeof value == 'string' && (
                    <GeoLocationComponent jsonString={value} />
                )}
                {customDisplay?.type === 'variantReference' && typeof value == 'string' && (
                    <VariantReferenceComponent jsonString={value} referenceGenomesInfo={referenceGenomesInfo} />
                )}
                {customDisplay?.type === 'fileList' && typeof value == 'string' && (
                    <FileListComponent jsonString={value} fileLinkOuts={data.fileLinkOuts} />
                )}
            </div>
        </div>
    );
};

const generateCleanHtml = (trustedHtml: string, userValue: string): string => {
    const cleanedValue = sanitizeHtml(userValue, {
        allowedTags: [],
        allowedAttributes: {},
        disallowedTagsMode: 'escape',
    });
    return trustedHtml.replace('__value__', cleanedValue);
};

export default CustomDisplayComponent;

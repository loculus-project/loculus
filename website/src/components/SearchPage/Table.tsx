import { capitalCase } from 'change-case';
import type { Dispatch, FC, ReactElement, SetStateAction } from 'react';
import { useEffect, useRef, useState } from 'react';
import { Tooltip } from 'react-tooltip';

import ScrollContainer from './ScrollContainer.jsx';
import { routes } from '../../routes/routes.ts';
import type { CustomDisplayType, Schema } from '../../types/config.ts';
import type { FileEntry, Metadatum, OrderBy, OrderDirection } from '../../types/lapis.ts';
import { deduplicateSemicolonSeparated } from '../../utils/deduplicateSemicolonSeparated';
import { formatNumberWithDefaultLocale } from '../../utils/formatNumber.tsx';
import { QcStatus } from '../common/QcStatus.tsx';
import MaterialSymbolsClose from '~icons/material-symbols/close';
import MaterialSymbolsSearchOff from '~icons/material-symbols/search-off';
import MdiTriangle from '~icons/mdi/triangle';
import MdiTriangleDown from '~icons/mdi/triangle-down';

const MAX_TOOLTIP_LENGTH = 150;

export type TableSequenceData = {
    [key: string]: Metadatum | undefined;
};

function formatField(value: Metadatum | undefined, type: string, fieldName?: string): string {
    if (value === null || value === undefined) {
        return '';
    }

    if (typeof value === 'number') {
        if (Number.isInteger(value)) {
            if (type === 'timestamp') {
                return new Date(value * 1000).toISOString().slice(0, 10);
            }
            return formatNumberWithDefaultLocale(value);
        }
        return value.toString();
    }

    if (typeof value === 'boolean') {
        return value ? 'True' : 'False';
    }

    if (fieldName?.toLowerCase().includes('affiliation')) {
        return deduplicateSemicolonSeparated(value);
    }

    return value;
}

type TableProps = {
    schema: Schema;
    data: TableSequenceData[];
    selectedSeqs: Set<string>;
    setSelectedSeqs: Dispatch<SetStateAction<Set<string>>>;
    previewedSeqId: string | null;
    setPreviewedSeqId: (seqId: string | null) => void;
    orderBy: OrderBy;
    setOrderByField: (field: string) => void;
    setOrderDirection: (direction: OrderDirection) => void;
    columnsToShow: string[];
};

const getColumnWidthStyle = (columnWidth: number | undefined) =>
    columnWidth !== undefined ? `${columnWidth}px` : `130px`;

type CellContentProps = {
    value: Metadatum | undefined;
    type: string;
    columnWidth: number | undefined;
    fieldName: string;
    customDisplayType?: CustomDisplayType;
};

const useTruncationTooltip = <T extends HTMLElement>(text: string) => {
    const ref = useRef<T>(null);
    const [isTruncated, setIsTruncated] = useState(false);

    useEffect(() => {
        if (ref.current) {
            setIsTruncated(ref.current.scrollWidth > ref.current.clientWidth);
        }
    }, [text]);

    const tooltipText = text.slice(0, MAX_TOOLTIP_LENGTH) + (text.length > MAX_TOOLTIP_LENGTH ? '..' : '');

    return { ref, isTruncated, tooltipText };
};

const CellContent: FC<CellContentProps> = ({ value, type, columnWidth, fieldName, customDisplayType }) => {
    const formattedValue = formatField(value, type, fieldName);
    const { ref, isTruncated, tooltipText } = useTruncationTooltip<HTMLSpanElement>(formattedValue);

    return (
        <span
            ref={ref}
            className='truncate block'
            style={{ maxWidth: getColumnWidthStyle(columnWidth) }}
            data-tooltip-id={isTruncated ? 'table-tip' : undefined}
            data-tooltip-content={isTruncated ? tooltipText : undefined}
        >
            {customDisplayType === 'qcStatus' && formattedValue !== '' ? (
                <QcStatus status={formattedValue} />
            ) : (
                formattedValue
            )}
        </span>
    );
};

type FileLinkProps = {
    fileEntry: FileEntry;
    columnWidth: number | undefined;
};

const FileLink: FC<FileLinkProps> = ({ fileEntry, columnWidth }) => {
    const { ref, isTruncated, tooltipText } = useTruncationTooltip<HTMLAnchorElement>(fileEntry.name);

    return (
        <a
            ref={ref}
            href={fileEntry.url}
            className='truncate inline-block align-top hover:underline'
            style={{ maxWidth: getColumnWidthStyle(columnWidth) }}
            data-tooltip-id={isTruncated ? 'table-tip' : undefined}
            data-tooltip-content={isTruncated ? tooltipText : undefined}
            onClick={(e) => e.stopPropagation()}
            onAuxClick={(e) => e.stopPropagation()}
        >
            {fileEntry.name}
        </a>
    );
};

const parseFileEntries = (value: string): FileEntry[] | undefined => {
    try {
        const parsed: unknown = JSON.parse(value);
        return Array.isArray(parsed) ? (parsed as FileEntry[]) : undefined;
    } catch {
        return undefined;
    }
};

const FilesCellContent: FC<CellContentProps> = ({ value, type, columnWidth, fieldName }) => {
    const fileEntries = typeof value === 'string' ? parseFileEntries(value) : undefined;
    if (fileEntries === undefined) {
        return <CellContent value={value} type={type} columnWidth={columnWidth} fieldName={fieldName} />;
    }
    return (
        <>
            {fileEntries.map((fileEntry) => (
                <div key={fileEntry.fileId}>
                    <FileLink fileEntry={fileEntry} columnWidth={columnWidth} />
                </div>
            ))}
        </>
    );
};

export const Table: FC<TableProps> = ({
    data,
    schema,
    selectedSeqs,
    setSelectedSeqs,
    setPreviewedSeqId,
    previewedSeqId,
    orderBy,
    setOrderByField,
    setOrderDirection,
    columnsToShow,
}) => {
    const primaryKey = schema.primaryKey;

    const columns = columnsToShow
        .map((field) => {
            const metadata = schema.metadata.find((m) => m.name === field);
            return {
                field,
                headerName: metadata?.displayName ?? capitalCase(field),
                type: metadata?.type ?? 'string',
                columnWidth: metadata?.columnWidth,
                order: metadata?.order ?? Number.MAX_SAFE_INTEGER,
                customDisplayType: metadata?.customDisplay?.type,
            };
        })
        .sort((a, b) => a.order - b.order);

    const isSortable = (column: { field: string; customDisplayType?: CustomDisplayType }) => {
        // File list columns return JSON but display file names,
        // so having sorting enabled would confuse users; the sort doesn't correspond
        // to what is displayed in the table.
        return column.customDisplayType !== 'fileList';
    };

    const handleSort = (field: string) => {
        if (orderBy.field === field) {
            if (orderBy.type === 'ascending') {
                setOrderDirection('descending');
            } else {
                setOrderDirection('ascending');
            }
        } else {
            setOrderByField(field);
            setOrderDirection('ascending');
        }
    };

    const mouseDownSelection = useRef('');
    const dragSelecting = useRef({ active: false, value: false, startY: 0 });

    useEffect(() => {
        const handleMouseUp = () => {
            dragSelecting.current = { active: false, value: false, startY: 0 };
        };
        window.addEventListener('mouseup', handleMouseUp);
        return () => {
            window.removeEventListener('mouseup', handleMouseUp);
        };
    }, []);

    const handleRowMouseDown = () => {
        const sel = window.getSelection();
        mouseDownSelection.current = sel?.toString() ?? '';
    };

    const handleRowClick = (e: React.MouseEvent<HTMLTableRowElement>, seqId: string) => {
        // Only treat as a row click if the user didn't change the selection
        const sel = window.getSelection();
        const current = sel?.toString() ?? '';
        if (current && current !== mouseDownSelection.current) {
            return;
        }

        const detectMob = () => {
            const toMatch = [/Android/i, /webOS/i, /iPhone/i, /iPod/i, /BlackBerry/i, /Windows Phone/i];

            return toMatch.some((toMatchItem) => {
                return navigator.userAgent.match(toMatchItem);
            });
        };

        if (e.button === 0) {
            const screenWidth = window.screen.width;

            if (!e.ctrlKey && !e.metaKey && screenWidth > 1024 && !detectMob()) {
                e.preventDefault();
                setPreviewedSeqId(seqId);
            } else {
                window.open(routes.sequenceEntryDetailsPage(seqId));
            }
        } else if (e.button === 1) {
            window.open(routes.sequenceEntryDetailsPage(seqId));
        }
    };

    const setRowSelected = (seqId: string, selected: boolean) => {
        setSelectedSeqs((prevSelectedSeqs) => {
            const newSelectedSeqs = new Set(prevSelectedSeqs);
            if (selected) {
                newSelectedSeqs.add(seqId);
            } else {
                newSelectedSeqs.delete(seqId);
            }
            return newSelectedSeqs;
        });
    };

    const clearSelection = () => setSelectedSeqs(new Set());

    const orderIcon: ReactElement =
        orderBy.type === 'ascending' ? (
            <MdiTriangle className='w-3 h-3 ml-1 inline' />
        ) : (
            <MdiTriangleDown className='w-3 h-3 ml-1 inline' />
        );

    return (
        <div className='text-sm'>
            <ScrollContainer>
                {/* Cap the width: react-tooltip uses max-content, and an over-wide tooltip widens the
                    page, which makes mobile browsers zoom out. */}
                <Tooltip id='table-tip' className='z-10 max-w-[min(36rem,calc(100vw-2rem))] wrap-anywhere' />
                {data.length !== 0 ? (
                    <table className='min-w-full text-left border-collapse'>
                        <thead>
                            <tr className='border-gray-400 border-b mb-100'>
                                <th className='px-2 py-2 md:pl-6 text-xs text-gray-500 cursor-pointer text-left'>
                                    {selectedSeqs.size > 0 && (
                                        <MaterialSymbolsClose
                                            className='inline w-3 h-3 mx-0.5'
                                            onClick={clearSelection}
                                        />
                                    )}
                                </th>
                                <th
                                    onClick={() => handleSort(primaryKey)}
                                    className='px-2 py-2 md:pl-6 text-xs font-medium tracking-wider text-gray-500 uppercase cursor-pointer text-left hover:text-gray-800'
                                >
                                    {capitalCase(primaryKey)} {orderBy.field === primaryKey && orderIcon}
                                </th>
                                {columns.map((c) => (
                                    <th
                                        key={c.field}
                                        onClick={() => isSortable(c) && handleSort(c.field)}
                                        className={
                                            'px-2 py-2 text-xs font-medium tracking-wider text-gray-500 uppercase box-content last:pr-6 text-left' +
                                            (isSortable(c) ? ' cursor-pointer hover:text-gray-800' : '')
                                        }
                                        style={{
                                            minWidth: getColumnWidthStyle(c.columnWidth),
                                        }}
                                    >
                                        {c.headerName} {orderBy.field === c.field && orderIcon}
                                    </th>
                                ))}
                            </tr>
                        </thead>
                        <tbody className='bg-white'>
                            {data.map((row, index) => (
                                <tr
                                    key={index}
                                    className={`hover:bg-primary-100 border-b border-gray-200 ${
                                        row[primaryKey] === previewedSeqId ? 'bg-gray-200' : ''
                                    } cursor-pointer`}
                                    onMouseDown={handleRowMouseDown}
                                    onClick={(e) => handleRowClick(e, row[primaryKey] as string)}
                                    onAuxClick={(e) => handleRowClick(e, row[primaryKey] as string)}
                                    data-testid='sequence-row'
                                >
                                    <td
                                        className='px-2 whitespace-nowrap text-primary-900 md:pl-6 select-none'
                                        onClick={(e) => {
                                            e.stopPropagation();
                                        }}
                                        onMouseDown={(e) => {
                                            const seqId = row[primaryKey] as string;
                                            const newValue = !selectedSeqs.has(seqId);
                                            dragSelecting.current = {
                                                active: false,
                                                value: newValue,
                                                startY: e.clientY,
                                            };
                                            setRowSelected(seqId, newValue);
                                        }}
                                        onMouseEnter={(e) => {
                                            const seqId = row[primaryKey] as string;
                                            const minMouseMovement = 5;
                                            if (
                                                dragSelecting.current.startY !== 0 &&
                                                Math.abs(e.clientY - dragSelecting.current.startY) > minMouseMovement
                                            ) {
                                                dragSelecting.current.active = true;
                                            }
                                            if (dragSelecting.current.active) {
                                                setRowSelected(seqId, dragSelecting.current.value);
                                                if (document.activeElement instanceof HTMLElement) {
                                                    document.activeElement.blur();
                                                }
                                            }
                                        }}
                                    >
                                        <input
                                            type='checkbox'
                                            className='w-4 h-4 text-primary-900 hover:text-primary-800 hover:no-underline pointer-events-none'
                                            checked={selectedSeqs.has(row[primaryKey] as string)}
                                            onChange={() => {
                                                const seqId = row[primaryKey] as string;
                                                setRowSelected(seqId, !selectedSeqs.has(seqId));
                                            }}
                                        />
                                    </td>

                                    <td
                                        className='px-2 py-2 whitespace-nowrap text-primary-900 md:pl-6'
                                        aria-label='SearchResult'
                                    >
                                        <a
                                            href={routes.sequenceEntryDetailsPage(row[primaryKey] as string)}
                                            className='text-primary-900 hover:text-primary-800 hover:no-underline'
                                            onClick={(e) => e.preventDefault()}
                                            onAuxClick={(e) => e.preventDefault()}
                                        >
                                            {row[primaryKey]}
                                        </a>
                                    </td>
                                    {columns.map((c) => (
                                        <td
                                            key={`${index}-${c.field}`}
                                            className='px-2 py-2 text-primary-900 box-content last:pr-6'
                                            style={{
                                                minWidth: getColumnWidthStyle(c.columnWidth),
                                            }}
                                        >
                                            {c.customDisplayType === 'fileList' ? (
                                                <FilesCellContent
                                                    value={row[c.field]}
                                                    type={c.type}
                                                    columnWidth={c.columnWidth}
                                                    fieldName={c.field}
                                                />
                                            ) : (
                                                <CellContent
                                                    value={row[c.field]}
                                                    type={c.type}
                                                    columnWidth={c.columnWidth}
                                                    fieldName={c.field}
                                                    customDisplayType={c.customDisplayType}
                                                />
                                            )}
                                        </td>
                                    ))}
                                </tr>
                            ))}
                        </tbody>
                    </table>
                ) : (
                    <div className='flex flex-col items-center py-16 text-center'>
                        <MaterialSymbolsSearchOff className='h-10 w-10 text-gray-300' aria-hidden='true' />
                        <p className='mt-3 text-base font-semibold text-gray-800'>No matching sequences</p>
                        <p className='mt-1 max-w-sm text-sm text-gray-500'>
                            Try removing some filters or broadening your search.
                        </p>
                    </div>
                )}
            </ScrollContainer>
        </div>
    );
};

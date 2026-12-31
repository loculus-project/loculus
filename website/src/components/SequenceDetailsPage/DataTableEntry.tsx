import React from 'react';

import DataTableEntryValue from './DataTableEntryValue';
import { type TableDataEntry } from './types';
import { type DataUseTermsHistoryEntry } from '../../types/backend';
import type { ReferenceGenomesInfo } from '../../types/referencesGenomes';

interface Props {
    data: TableDataEntry;
    dataUseTermsHistory: DataUseTermsHistoryEntry[];
    referenceGenomesInfo: ReferenceGenomesInfo;
    isRestricted?: boolean;
}

const DataTableComponent: React.FC<Props> = ({ data, dataUseTermsHistory, referenceGenomesInfo, isRestricted }) => {
    const { label, type } = data;
    return (
        <>
            {type.kind === 'metadata' && (
                <div className='text-sm grid my-1 grid-cols-[9rem_minmax(0,1fr)] sm:grid-cols-[200px_minmax(0,1fr)]'>
                    <div className='font-medium text-gray-900 break-inside-avoid pr-4'>{label}</div>
                    <DataTableEntryValue
                        data={data}
                        dataUseTermsHistory={dataUseTermsHistory}
                        referenceGenomesInfo={referenceGenomesInfo}
                        isRestricted={isRestricted}
                    />
                </div>
            )}

            {type.kind === 'mutation' && (
                <div className='text-sm my-1'>
                    <div className='font-medium text-gray-900 break-inside-avoid py-2'>{label}</div>
                    <DataTableEntryValue
                        data={data}
                        dataUseTermsHistory={dataUseTermsHistory}
                        referenceGenomesInfo={referenceGenomesInfo}
                        isRestricted={isRestricted}
                    />
                </div>
            )}
        </>
    );
};

export default DataTableComponent;

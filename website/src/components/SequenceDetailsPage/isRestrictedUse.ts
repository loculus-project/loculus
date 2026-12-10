import { DATA_USE_TERMS_FIELD } from '../../settings';
import { type TableDataEntry } from './types';

export const isRestrictedUse = (tableData: TableDataEntry[]) => {
    const dataUseTerms = tableData.find((entry) => entry.name === DATA_USE_TERMS_FIELD);
    return dataUseTerms?.value.toString().toUpperCase() === 'RESTRICTED';
};

import { useId } from 'react';

import { NormalTextField } from './NormalTextField';
import type { FieldValueUpdate, MetadataFilter, SetSomeFieldValues } from '../../../types/config.ts';
import { NOT_NULL_QUERY_VALUE } from '../../../utils/search.ts';
import { Checkbox } from '../../common/Checkbox.tsx';

type FileListFieldProps = {
    field: MetadataFilter;
    fieldValue: string | number;
    setSomeFieldValues: SetSomeFieldValues;
};

/** Presence checkbox + optional substring filter for fileList columns ('' = off, _notnull_ = any files, text = substring). */
export const FileListField = ({ field, fieldValue, setSomeFieldValues }: FileListFieldProps) => {
    const checkboxId = useId();
    const isChecked = fieldValue !== '';
    const textValue = fieldValue === NOT_NULL_QUERY_VALUE ? '' : fieldValue;
    const label = field.displayName ?? field.name;

    return (
        <div className='mb-2'>
            <div className='flex items-center gap-2 mb-1'>
                <Checkbox
                    id={checkboxId}
                    size='sm'
                    checked={isChecked}
                    onChange={(e) => setSomeFieldValues([field.name, e.target.checked ? NOT_NULL_QUERY_VALUE : ''])}
                />
                <label htmlFor={checkboxId} className='text-sm text-gray-700'>
                    Has {label.toLowerCase()}
                </label>
            </div>
            {isChecked && (
                <NormalTextField
                    field={{ ...field, displayName: `${label} contains` }}
                    fieldValue={textValue}
                    setSomeFieldValues={(...fieldValuesToSet) =>
                        setSomeFieldValues(
                            ...fieldValuesToSet.map(([name, value]): FieldValueUpdate => [
                                name,
                                value === '' ? NOT_NULL_QUERY_VALUE : value,
                            ]),
                        )
                    }
                />
            )}
        </div>
    );
};

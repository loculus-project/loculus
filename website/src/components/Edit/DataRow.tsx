import { type FC } from 'react';

import { InputField as InputFieldComponent, type Row } from './InputField.tsx';
import type { InputField } from '../../types/config.ts';
import { InputFieldTooltip } from '../Submission/InputFieldTooltip.tsx';
import { TextWithLinks } from '../common/FormattedText.tsx';
import { HoverTooltip } from '../common/HoverTooltip.tsx';
import WarningAmberIcon from '~icons/ic/baseline-warning-amber';
import DangerousTwoToneIcon from '~icons/ic/twotone-dangerous';
import MaterialSymbolsInfoOutline from '~icons/material-symbols/info-outline';

type EditableRowProps = {
    inputField: InputField;
    row: Row;
    onChange: (editedRow: Row) => void;
};

export const EditableDataRow: FC<EditableRowProps> = ({ inputField, row, onChange }) => {
    const isEdited = row.value !== row.initialValue;
    const colorClassName =
        !isEdited && row.errors.length > 0
            ? 'border-red-400 bg-red-50'
            : !isEdited && row.warnings.length > 0
              ? 'border-yellow-400 bg-yellow-50'
              : 'border-gray-200';

    const hasDescription = [inputField.definition, inputField.guidance, inputField.example].some(
        (value) => value !== undefined,
    );

    const label = inputField.displayName ?? inputField.name;

    // split label to attach icon later on to prevent the icon wrapping alone
    // (https://www.codemzy.com/blog/prevent-icon-wrap-javascript)
    const labelArr = label.trim().split(' ');
    const lastWord = labelArr.pop();
    const startOfLabel = labelArr.join(' ');

    return (
        <>
            <tr className='table-fixed w-full'>
                <td className='w-1/4 relative'>
                    <label htmlFor={row.key}>
                        {startOfLabel.length > 0 && <span>{startOfLabel} </span>}
                        <span className='whitespace-nowrap'>
                            {lastWord}
                            {hasDescription && (
                                <>
                                    <span
                                        className='inline-block shrink-0 ml-1 mb-0.5'
                                        data-tooltip-id={'field-tooltip' + row.key}
                                    >
                                        <MaterialSymbolsInfoOutline className='h-4 w-4 text-gray-500' />
                                    </span>
                                    <InputFieldTooltip
                                        id={'field-tooltip' + row.key}
                                        field={inputField}
                                        includeExample={true}
                                    />
                                </>
                            )}
                        </span>
                    </label>
                </td>
                <td className='text-right'>
                    <div className={`pr-2 flex flex-row items-center ${isEdited ? 'invisible' : ''}`}>
                        <ErrorAndWarningIcons row={row} />
                    </div>
                </td>
                <td className='w-3/4'>
                    <InputFieldComponent
                        row={row}
                        onChange={onChange}
                        colorClassName={colorClassName}
                        options={inputField.options}
                    />
                </td>
            </tr>
            {row.warnings.length + row.errors.length > 0 ? (
                <tr>
                    <td />
                    <td />
                    <td
                        className={`relative -top-1.5 text-sm whitespace-pre-line ${isEdited ? 'text-gray-500' : 'text-gray-700'}`}
                    >
                        {row.errors.length > 0 && (
                            <div className={`border-l-4 pl-3 ${isEdited ? 'border-gray-200' : 'border-red-500'}`}>
                                {row.errors.map((error) => (
                                    <p key={error}>
                                        <TextWithLinks text={error} />
                                        {inputField.options !== undefined && ' Choose a value from the list.'}
                                    </p>
                                ))}
                                {inputField.example !== undefined && <p>Example: {inputField.example}</p>}
                            </div>
                        )}
                        {row.warnings.length > 0 && (
                            <div className={`border-l-4 pl-3 ${isEdited ? 'border-gray-200' : 'border-yellow-500'}`}>
                                {row.warnings.map((warning) => (
                                    <p key={warning}>
                                        <TextWithLinks text={warning} />
                                    </p>
                                ))}
                            </div>
                        )}
                    </td>
                </tr>
            ) : null}
        </>
    );
};

type ErrorAndWarningIconsProps = {
    row: Row;
};
const ErrorAndWarningIcons: FC<ErrorAndWarningIconsProps> = ({ row }) => {
    return (
        <>
            {row.errors.length > 0 ? (
                <HoverTooltip content={row.errors.join('\n')} variant='error' className='text-error'>
                    <DangerousTwoToneIcon />
                </HoverTooltip>
            ) : null}
            {row.warnings.length > 0 ? (
                <HoverTooltip content={row.warnings.join('\n')} variant='warning' className='text-warning'>
                    <WarningAmberIcon />
                </HoverTooltip>
            ) : null}
        </>
    );
};

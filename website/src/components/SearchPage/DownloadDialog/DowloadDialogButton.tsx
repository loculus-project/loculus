import type { FC } from 'react';

import { formatNumberWithDefaultLocale } from '../../../utils/formatNumber';
import { Button } from '../../common/Button';
import { type SequenceFilter } from './SequenceFilters';

type DownloadDialogButtonProps = {
    onClick: () => void;
    sequenceFilter: SequenceFilter;
};

/**
 * The button that is displayed above the table and used to open the dialog.
 * Also shows the number of selected entries, if a selection is made in the table.
 */
export const DownloadDialogButton: FC<DownloadDialogButtonProps> = ({ onClick, sequenceFilter }) => {
    let buttonText: string;
    let buttonWidthClass: string; // fix the width so we don't get layout shifts with changing number of selected entries
    const sequenceCount = sequenceFilter.sequenceCount();
    if (sequenceCount === undefined) {
        buttonText = 'Download all entries';
        buttonWidthClass = 'min-w-44';
    } else {
        const formattedCount = formatNumberWithDefaultLocale(sequenceCount);
        const entries = sequenceCount === 1 ? 'entry' : 'entries';
        buttonText = `Download ${formattedCount} selected ${entries}`;
        buttonWidthClass = 'min-w-60'; // avoids a width jump for up to two digit numbers; grows beyond that
    }
    return (
        <Button variant='outline' className={`${buttonWidthClass} whitespace-nowrap`} onClick={onClick}>
            {buttonText}
        </Button>
    );
};

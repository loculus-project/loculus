import type { FC } from 'react';

import { COLORS } from '../SequenceDetailsPage/MutationBadge';

const statusColors = new Map([
    ['good', COLORS.T],
    ['mediocre', COLORS.L],
    ['bad', COLORS.N],
]);

/** Shows a Nextclade QC status as a pill in its associated colour. Unknown statuses are shown in grey. */
export const QcStatus: FC<{ status: string }> = ({ status }) => (
    <span
        className='inline-block px-[4px] pt-[2px] pb-[4px] leading-none rounded-[3px] text-gray-900 bg-gray-200'
        style={{ backgroundColor: statusColors.get(status) }}
    >
        {status}
    </span>
);

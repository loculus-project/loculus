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
        className='px-[4px] py-[2px] rounded-[3px] font-mono text-xs text-gray-900 bg-gray-200'
        style={{ backgroundColor: statusColors.get(status) }}
    >
        {status}
    </span>
);

import type { FC } from 'react';

const statusClassNames = new Map([
    ['good', 'text-green-700'],
    ['mediocre', 'text-yellow-700'],
    ['bad', 'text-red-700'],
]);

/** Shows a Nextclade QC status in its associated colour. Unknown statuses are shown uncoloured. */
export const QcStatus: FC<{ status: string }> = ({ status }) => (
    <span className={statusClassNames.get(status)}>{status}</span>
);

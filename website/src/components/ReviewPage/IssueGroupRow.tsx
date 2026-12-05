import type { IssueGroup } from './groupProcessingIssues.ts';
import { Button } from '../common/Button';

const SHOWN_VALUES = 5;

type IssueGroupRowProps<E> = {
    group: IssueGroup<E>;
    fieldLabel: string;
    /** What one entry is called: 'sequence' on the review page, 'row' in the submission preflight. */
    entryNoun: string;
    entryLabel: (entry: E) => string;
    isExpanded: boolean;
    /** Omit to hide the IDs toggle, e.g. for a problem of a whole file. */
    toggleExpanded?: () => void;
    isActive?: boolean;
    onShow?: () => void;
    onFix?: () => void;
};

/** One group of identical errors or warnings, shared by the review page summary and the submission preflight. */
export const IssueGroupRow = <E,>({
    group,
    fieldLabel,
    entryNoun,
    entryLabel,
    isExpanded,
    toggleExpanded,
    isActive = false,
    onShow,
    onFix,
}: IssueGroupRowProps<E>) => {
    const color = group.severity === 'error' ? 'border-red-600' : 'border-yellow-400';
    const count = group.entries.length;
    const hasSuggestions = group.valueCounts.some(({ suggestion }) => suggestion !== undefined);
    return (
        <li className={`px-3 py-2 border-l-4 ${color} ${isActive ? 'bg-primary-50' : ''}`} data-testid='issue-group'>
            <div className='flex items-start gap-3'>
                <div className='grow text-sm'>
                    <span className='font-semibold'>{count}</span> {entryNoun}
                    {count === 1 ? '' : 's'} · <span className='text-gray-500'>{group.severity}</span> ·{' '}
                    <span className='font-medium'>{fieldLabel}</span>
                    <div className='text-gray-700 break-words'>{group.exampleMessage}</div>
                    {(group.valueCounts.length > 1 || hasSuggestions) && (
                        <div className='text-xs text-gray-500 mt-1'>
                            Values:{' '}
                            {group.valueCounts.slice(0, SHOWN_VALUES).map(({ value, count: n, suggestion }, i) => (
                                <span key={value}>
                                    {i > 0 && ', '}
                                    <code>{value === '' ? '(empty)' : value}</code> ({n})
                                    {suggestion !== undefined && (
                                        <>
                                            {' '}
                                            → did you mean <code>{suggestion}</code>?
                                        </>
                                    )}
                                </span>
                            ))}
                            {group.valueCounts.length > SHOWN_VALUES &&
                                `, and ${group.valueCounts.length - SHOWN_VALUES} more`}
                        </div>
                    )}
                    {group.hint !== undefined && (
                        <div className='text-xs text-gray-500 mt-1 break-words'>{group.hint}</div>
                    )}
                    {isExpanded && (
                        <div className='text-xs text-gray-600 mt-1 max-h-32 overflow-y-auto'>
                            {group.entries.map(entryLabel).join(', ')}
                        </div>
                    )}
                </div>
                <div className='flex gap-2 shrink-0 text-sm'>
                    {toggleExpanded && (
                        <Button className='text-primary-600 hover:underline' onClick={toggleExpanded}>
                            {isExpanded ? 'Hide IDs' : 'IDs'}
                        </Button>
                    )}
                    {onShow && (
                        <Button className='text-primary-600 hover:underline' onClick={onShow}>
                            {isActive ? 'Show all' : 'Show only these'}
                        </Button>
                    )}
                    {onFix && (
                        <Button className='border rounded-md px-2 bg-primary-600 text-white' onClick={onFix}>
                            Fix all {count}…
                        </Button>
                    )}
                </div>
            </div>
        </li>
    );
};

import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import type { MetadataFilter } from '../../../types/config.ts';
import { NOT_NULL_QUERY_VALUE } from '../../../utils/search.ts';
import { FileListField } from './FileListField';

const field: MetadataFilter = {
    name: 'rawReads',
    displayName: 'Raw reads',
    type: 'string',
    substringSearch: true,
    customDisplay: { type: 'fileList' },
};

describe('FileListField', () => {
    it('renders an unchecked checkbox and no text field when there is no value', () => {
        render(<FileListField field={field} fieldValue='' setSomeFieldValues={vi.fn()} />);

        expect(screen.getByLabelText('Has raw reads')).not.toBeChecked();
        expect(screen.queryByLabelText('Raw reads contains')).not.toBeInTheDocument();
    });

    it('sets the not-null sentinel when the checkbox is ticked', () => {
        const setSomeFieldValues = vi.fn();
        render(<FileListField field={field} fieldValue='' setSomeFieldValues={setSomeFieldValues} />);

        fireEvent.click(screen.getByLabelText('Has raw reads'));

        expect(setSomeFieldValues).toHaveBeenCalledWith(['rawReads', NOT_NULL_QUERY_VALUE]);
    });

    it('shows an empty text field when checked without text', () => {
        render(<FileListField field={field} fieldValue={NOT_NULL_QUERY_VALUE} setSomeFieldValues={vi.fn()} />);

        expect(screen.getByLabelText('Has raw reads')).toBeChecked();
        expect(screen.getByLabelText('Raw reads contains')).toHaveValue('');
    });

    it('sets the typed text as value', () => {
        const setSomeFieldValues = vi.fn();
        render(
            <FileListField field={field} fieldValue={NOT_NULL_QUERY_VALUE} setSomeFieldValues={setSomeFieldValues} />,
        );

        fireEvent.change(screen.getByLabelText('Raw reads contains'), { target: { value: 'fastq' } });

        expect(setSomeFieldValues).toHaveBeenLastCalledWith(['rawReads', 'fastq']);
    });

    it('falls back to the not-null sentinel when the text is cleared', () => {
        const setSomeFieldValues = vi.fn();
        render(<FileListField field={field} fieldValue='fastq' setSomeFieldValues={setSomeFieldValues} />);

        fireEvent.change(screen.getByLabelText('Raw reads contains'), { target: { value: '' } });

        expect(setSomeFieldValues).toHaveBeenLastCalledWith(['rawReads', NOT_NULL_QUERY_VALUE]);
    });

    it('clears the value when the checkbox is unticked', () => {
        const setSomeFieldValues = vi.fn();
        render(<FileListField field={field} fieldValue='fastq' setSomeFieldValues={setSomeFieldValues} />);

        expect(screen.getByLabelText('Raw reads contains')).toHaveValue('fastq');
        fireEvent.click(screen.getByLabelText('Has raw reads'));

        expect(setSomeFieldValues).toHaveBeenCalledWith(['rawReads', '']);
    });
});

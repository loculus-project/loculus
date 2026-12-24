import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';

import { ErrorFeedback } from './ErrorFeedback';

describe('ErrorFeedback', () => {
    it('shows the message as an alert', () => {
        render(<ErrorFeedback message='Something went wrong' />);

        expect(screen.getByRole('alert')).toHaveTextContent('Something went wrong');
    });

    it('disappears and calls onClose when closed', async () => {
        const onClose = vi.fn();
        render(<ErrorFeedback message='Something went wrong' onClose={onClose} />);

        await userEvent.click(screen.getByRole('button', { name: 'CLOSE' }));

        expect(screen.queryByRole('alert')).not.toBeInTheDocument();
        expect(onClose).toHaveBeenCalledOnce();
    });
});

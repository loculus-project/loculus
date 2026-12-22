import { type FC, useState } from 'react';

import { Button } from './common/Button';

type ErrorFeedbackProps = {
    message: string;
    onClose?: () => void;
};
export const ErrorFeedback: FC<ErrorFeedbackProps> = ({ message, onClose }) => {
    const [open, setOpen] = useState(true);

    if (!open) {
        return null;
    }

    const handleClose = () => {
        setOpen(false);
        onClose?.();
    };

    return (
        <div
            role='alert'
            className='fixed z-[1400] top-2 left-2 right-2 sm:top-6 sm:left-1/2 sm:right-auto sm:-translate-x-1/2 sm:min-w-72 flex flex-wrap items-center rounded bg-neutral-800 px-4 py-1.5 text-sm text-white shadow-lg'
        >
            <div className='min-w-0 py-2 wrap-anywhere'>{message}</div>
            <div className='ml-auto -mr-2 pl-4'>
                <Button className='rounded px-2 py-1 font-medium hover:bg-white/10' onClick={handleClose}>
                    CLOSE
                </Button>
            </div>
        </div>
    );
};

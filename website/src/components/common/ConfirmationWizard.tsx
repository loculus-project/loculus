import { type FC, type ReactNode, useState } from 'react';
import { confirmAlert } from 'react-confirm-alert';

import { Button } from './Button';
import { ModalBox } from './ModalBox';

export type ConfirmationWizardStep = {
    /** Stable identifier of the step, used as React key. */
    id: string;
    content: ReactNode;
    confirmButtonText: string;
    /** Label of the button that closes the wizard. Only shown on the first step; later steps show 'Back' instead. */
    closeButtonText: string;
};

type ConfirmationWizardProps = {
    steps: ConfirmationWizardStep[];
    ariaLabel: string;
    onConfirmation: () => void;
    onClose: () => void;
};

/**
 * Walks the user through a sequence of confirmation steps, one at a time.
 * Confirming the last step calls `onConfirmation`.
 */
export const ConfirmationWizard: FC<ConfirmationWizardProps> = ({ steps, ariaLabel, onConfirmation, onClose }) => {
    const [stepIndex, setStepIndex] = useState(0);
    const step = steps[stepIndex];
    const isFirstStep = stepIndex === 0;

    const next = () => {
        if (stepIndex === steps.length - 1) {
            onConfirmation();
        } else {
            setStepIndex(stepIndex + 1);
        }
    };

    return (
        <ModalBox role='dialog' aria-modal='true' aria-label={ariaLabel}>
            <Button type='button' circle size='sm' variant='ghost' className='absolute right-2 top-2' onClick={onClose}>
                ✕
            </Button>
            {steps.length > 1 && (
                <p className='text-xs font-medium text-gray-600 mb-2'>
                    Step {stepIndex + 1} of {steps.length}
                </p>
            )}
            <div key={step.id}>{step.content}</div>
            <div className='flex justify-end gap-4 mt-4'>
                <Button
                    type='button'
                    variant='outline'
                    onClick={isFirstStep ? onClose : () => setStepIndex(stepIndex - 1)}
                >
                    {isFirstStep ? step.closeButtonText : 'Back'}
                </Button>
                <Button type='button' variant='primary' onClick={next}>
                    {step.confirmButtonText}
                </Button>
            </div>
        </ModalBox>
    );
};

/** Opens a `ConfirmationWizard` in a modal overlay. Clicking outside the modal does not close it. */
export const displayConfirmationWizard = ({
    steps,
    ariaLabel,
    onConfirmation,
}: {
    steps: ConfirmationWizardStep[];
    ariaLabel: string;
    onConfirmation: () => void;
}) => {
    confirmAlert({
        closeOnClickOutside: false,
        customUI: ({ onClose }) => (
            <ConfirmationWizard
                steps={steps}
                ariaLabel={ariaLabel}
                onConfirmation={() => {
                    onClose();
                    onConfirmation();
                }}
                onClose={onClose}
            />
        ),
    });
};

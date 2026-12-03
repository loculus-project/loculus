import { Dialog, DialogPanel, Transition } from '@headlessui/react';
import React, { useEffect, useState } from 'react';

import { getClientLogger } from '../../clientLogger.ts';
import { routes } from '../../routes/routes';
import { type Group } from '../../types/backend';
import type { SequenceFlaggingConfig } from '../../types/config.ts';
import { type DetailsJson, detailsJsonSchema } from '../../types/detailsJson.ts';
import { type ReferenceGenomesInfo } from '../../types/referencesGenomes';
import { getSegmentNames } from '../../utils/sequenceTypeHelpers.ts';
import { SequenceDataUI } from '../SequenceDetailsPage/SequenceDataUI';
import { SequenceEntryHistoryMenu } from '../SequenceDetailsPage/SequenceEntryHistoryMenu';
import SequencesBanner from '../SequenceDetailsPage/SequencesBanner.tsx';
import { isRestrictedUse } from '../SequenceDetailsPage/isRestrictedUse';
import { Button } from '../common/Button';
import { DropdownMenu, DropdownMenuItem } from '../common/DropdownMenu';
import { useRestrictedUseDownloadConfirmation } from '../common/RestrictedUseDownloadDialog';
import CharmMenuKebab from '~icons/charm/menu-kebab';
import IcBaselineDownload from '~icons/ic/baseline-download';
import MaterialSymbolsClose from '~icons/material-symbols/close';
import MaterialSymbolsLightWidthFull from '~icons/material-symbols-light/width-full';
import MdiDockBottom from '~icons/mdi/dock-bottom';
import OouiNewWindowLtr from '~icons/ooui/new-window-ltr';

const BUTTONCLASS =
    'inline-flex justify-center px-4 py-2 text-sm font-medium text-gray-900 border border-transparent rounded-md hover:bg-blue-200 focus:outline-hidden focus-visible:ring-2 focus-visible:ring-offset-2 focus-visible:ring-primary-500';

interface SeqPreviewModalProps {
    seqId: string;
    accessToken?: string;
    isOpen: boolean;
    onClose: () => void;
    referenceGenomesInfo: ReferenceGenomesInfo;
    sequenceFlaggingConfig: SequenceFlaggingConfig | undefined;
    myGroups: Group[];
    isHalfScreen?: boolean;
    setIsHalfScreen: (isHalfScreen: boolean) => void;
    setPreviewedSeqId?: (seqId: string | null) => void;
}

const logger = getClientLogger('SeqPreviewModal');

export const SeqPreviewModal: React.FC<SeqPreviewModalProps> = ({
    seqId,
    accessToken,
    isOpen,
    onClose,
    referenceGenomesInfo,
    sequenceFlaggingConfig,
    myGroups,
    isHalfScreen = false,
    setIsHalfScreen,
    setPreviewedSeqId,
}) => {
    const [isLoading, setIsLoading] = useState(true);
    const [data, setData] = useState<DetailsJson | null>(null);
    const [isError, setIsError] = useState(false);

    useEffect(() => {
        if (!seqId) return;
        const controller = new AbortController();
        const isCurrent = () => !controller.signal.aborted;
        setIsLoading(true);
        setIsError(false);
        void fetch(`/seq/${seqId}/details.json`, { signal: controller.signal })
            .then((res) => res.json())
            .then((json) => {
                try {
                    return detailsJsonSchema.parse(json);
                } catch (e) {
                    void logger.error(`Failed to parse JSON: ${e}`);
                    throw e;
                }
            })
            .then((details) => isCurrent() && setData(details))
            .catch(() => isCurrent() && setIsError(true))
            .finally(() => isCurrent() && setIsLoading(false));
        return () => controller.abort();
    }, [accessToken, seqId]);

    const content = (
        <div
            className={`mt-4 text-gray-700 overflow-y-auto ${isHalfScreen ? 'h-[calc(50vh-9rem)]' : 'h-[calc(100vh-9rem)]'}`}
        >
            {!isLoading && data !== null && (
                <SequencesBanner
                    sequenceEntryHistory={data.sequenceEntryHistory}
                    accessionVersion={data.accessionVersion}
                    setPreviewedSeqId={setPreviewedSeqId}
                />
            )}

            {isLoading ? (
                <div>Loading...</div>
            ) : data !== null && !isError ? (
                <div className='px-6'>
                    <SequenceDataUI
                        sequenceData={data}
                        organism={data.organism}
                        accessionVersion={data.accessionVersion}
                        schema={data.schema}
                        clientConfig={data.clientConfig}
                        sequenceCitations={data.sequenceCitations}
                        referenceGenomesInfo={referenceGenomesInfo}
                        myGroups={myGroups}
                        accessToken={accessToken}
                        sequenceFlaggingConfig={sequenceFlaggingConfig}
                        onRevokeSuccess={onClose}
                    />
                </div>
            ) : (
                <div>Failed to load sequence data</div>
            )}
        </div>
    );

    const controls = (
        <div className='flex justify-between items-center'>
            <div className='text-xl font-medium leading-6 text-primary-700 pl-6'>{seqId}</div>
            <div className='flex items-center'>
                {data !== null && data.sequenceEntryHistory.length > 1 && (
                    <SequenceEntryHistoryMenu
                        sequenceEntryHistory={data.sequenceEntryHistory}
                        accessionVersion={seqId}
                        handleSelect={setPreviewedSeqId}
                    />
                )}
                <Button
                    type='button'
                    className={BUTTONCLASS}
                    onClick={() => setIsHalfScreen(!isHalfScreen)}
                    title={isHalfScreen ? 'Expand sequence details view' : 'Dock sequence details view'}
                    data-testid='toggle-half-screen-button'
                >
                    {isHalfScreen ? (
                        <MaterialSymbolsLightWidthFull className='w-6 h-6' />
                    ) : (
                        <MdiDockBottom className='w-6 h-6' />
                    )}
                </Button>
                <DownloadButton
                    seqId={seqId}
                    allowFastaDownload={getSegmentNames(referenceGenomesInfo).length > 0}
                    isRestricted={data !== null && isRestrictedUse(data.tableData)}
                />
                <a href={routes.sequenceEntryDetailsPage(seqId)} title='Open in full window' className={BUTTONCLASS}>
                    <OouiNewWindowLtr className='w-6 h-6' />
                </a>
                <Button
                    type='button'
                    className={BUTTONCLASS}
                    onClick={onClose}
                    title='Close'
                    data-testid='close-preview-button'
                >
                    <MaterialSymbolsClose className='w-6 h-6' />
                </Button>
            </div>
        </div>
    );

    return (
        <Transition appear show={isOpen} as={React.Fragment}>
            {isHalfScreen ? (
                <div
                    className='fixed bottom-0 w-full left-0 z-40 bg-white p-6 border-t border-gray-400'
                    data-testid='half-screen-preview'
                >
                    {controls}
                    {content}
                </div>
            ) : (
                <Dialog as='div' className='relative z-40' onClose={onClose}>
                    <div className='fixed inset-0 bg-black/30' aria-hidden='true' />
                    <div className='fixed inset-0 overflow-y-auto'>
                        <div className='flex min-h-full items-center justify-center px-8 py-8'>
                            <DialogPanel
                                data-testid='sequence-preview-modal'
                                className='w-full overflow-hidden text-left bg-white shadow-xl rounded-2xl p-6 pb-0'
                            >
                                {controls}
                                {content}
                            </DialogPanel>
                        </div>
                    </div>
                </Dialog>
            )}
        </Transition>
    );
};

interface DownloadButtonProps {
    seqId: string;
    allowFastaDownload?: boolean;
    isRestricted: boolean;
}

const DownloadButton: React.FC<DownloadButtonProps> = ({ seqId, allowFastaDownload = true, isRestricted }) => {
    const { onDownloadLinkClick, confirmationDialog } = useRestrictedUseDownloadConfirmation(isRestricted);
    return (
        <>
            <DropdownMenu
                className='inline-block'
                align='end'
                panelClassName='w-52 -mr-4'
                trigger={
                    <Button className={BUTTONCLASS}>
                        <IcBaselineDownload className='w-6 h-6' />

                        <CharmMenuKebab className=' w-4 h-6 -ml-1.5 pb-1 pt-1.5' />
                    </Button>
                }
            >
                {allowFastaDownload && (
                    <DropdownMenuItem href={routes.sequenceEntryFastaPage(seqId, true)} onClick={onDownloadLinkClick}>
                        Download FASTA
                    </DropdownMenuItem>
                )}
                <DropdownMenuItem href={routes.sequenceEntryTsvPage(seqId, true)} onClick={onDownloadLinkClick}>
                    Download metadata TSV
                </DropdownMenuItem>
            </DropdownMenu>
            {confirmationDialog}
        </>
    );
};

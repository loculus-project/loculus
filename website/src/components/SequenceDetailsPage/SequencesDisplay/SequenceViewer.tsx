import { noCase } from 'change-case';
import { type FC } from 'react';

import { SequenceActionButtons } from './SequenceActionButtons.tsx';
import { getLapisUrl } from '../../../config.ts';
import { useLapisQuery } from '../../../hooks/useLapis.ts';
import { getErrorMessage } from '../../../services/apiRequest.ts';
import type { SequenceEndpoint } from '../../../services/lapisApi.ts';
import type { ClientConfig } from '../../../types/runtimeConfig.ts';
import { type FastaEntry, parseFasta } from '../../../utils/parseFasta.ts';
import { isAlignedSequence, isUnalignedSequence, type SequenceType } from '../../../utils/sequenceTypeHelpers.ts';
import { FixedLengthTextViewer } from '../../common/FixedLengthTextViewer.tsx';
import { Spinner } from '../../common/Spinner';

const LINE_LENGTH = 100;

type Props = {
    organism: string;
    accessionVersion: string;
    clientConfig: ClientConfig;
    sequenceType: SequenceType;
    useLapisMultiSegmentedEndpoint: boolean;
    isRestricted?: boolean;
};

export const SequencesViewer: FC<Props> = ({
    organism,
    accessionVersion,
    clientConfig,
    sequenceType,
    useLapisMultiSegmentedEndpoint,
    isRestricted = false,
}) => {
    const { data, error, isLoading } = useSequence(
        getLapisUrl(clientConfig, organism),
        accessionVersion,
        sequenceType,
        useLapisMultiSegmentedEndpoint,
    );

    if (error !== null) {
        return (
            <div className='text-error'>
                Failed to load {noCase(sequenceType.type)} sequence {sequenceType.name.lapisName}:{' '}
                {getErrorMessage(error)}
            </div>
        );
    }

    if (isLoading) {
        return <Spinner size='lg' />;
    }

    if (data === null) {
        return <span className='text-gray-600 italic'>None</span>;
    }

    const sequenceName = data.name + (sequenceType.name.name === 'main' ? '' : `_${sequenceType.name.name}`);
    const header = '>' + sequenceName;

    return (
        <div className='relative'>
            <div className='absolute top-0 right-0 z-10'>
                <SequenceActionButtons
                    sequenceName={sequenceName}
                    sequence={data.sequence}
                    isRestricted={isRestricted}
                />
            </div>
            <div className='h-80 overflow-auto'>
                <FixedLengthTextViewer text={data.sequence} maxLineLength={LINE_LENGTH} header={header} />
            </div>
        </div>
    );
};

function useSequence(
    lapisUrl: string,
    accessionVersion: string,
    sequenceType: SequenceType,
    useLapisMultiSegmentedEndpoint: boolean,
) {
    return useLapisQuery(
        lapisUrl,
        'sequencesFasta',
        {
            request: { accessionVersion },
            endpoint: sequenceEndpoint(sequenceType, useLapisMultiSegmentedEndpoint),
        },
        { select: firstFastaEntry },
    );
}

/**
 * Module-level so react-query only re-parses when the response changes, not on every render.
 * If parseFasta throws on malformed FASTA, react-query returns the error as the query's `error`.
 */
function firstFastaEntry(fasta: string): FastaEntry | null {
    return parseFasta(fasta)[0] ?? null;
}

function sequenceEndpoint(sequenceType: SequenceType, isMultiSegmented: boolean): SequenceEndpoint {
    const name = sequenceType.name.lapisName;
    if (isUnalignedSequence(sequenceType)) {
        return { kind: 'unalignedNucleotide', name: isMultiSegmented ? name : undefined };
    }
    if (isAlignedSequence(sequenceType)) {
        return { kind: 'alignedNucleotide', name: isMultiSegmented ? name : undefined };
    }
    return { kind: 'alignedAminoAcid', name };
}

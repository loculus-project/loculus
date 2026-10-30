import z from 'zod';

import { mutationProportionCount, orderDirection } from './lapis.ts';
import { referenceGenomesSchema } from './referencesGenomes.ts';

export const FASTA_IDS_SEPARATOR = ' ';
export const DEFAULT_NUC_MUTATION_DETAILS_HEADER = 'Nucleotide mutations';
export const DEFAULT_AA_MUTATION_DETAILS_HEADER = 'Amino acid substitutions';

// These metadata types need to be kept in sync with the backend config class `MetadataType` in Config.kt
export const metadataPossibleTypes = z.enum([
    'string',
    'date',
    'int',
    'float',
    'timestamp',
    'boolean',
    'authors',
] as const);

export const mutationBadgeData = mutationProportionCount.pick({
    sequenceName: true,
    mutationFrom: true,
    position: true,
    mutationTo: true,
});

export const segmentedMutations = z.object({
    segment: z.string(),
    mutations: z.array(mutationBadgeData),
});

export const segmentedMutationStrings = z.object({
    segment: z.string(),
    mutations: z.array(z.string()),
});

export const linkMenuItem = z.object({
    name: z.string(),
    url: z.string(),
});

export const customDisplayTypes = z.enum([
    'badge',
    'dataUseTerms',
    'fileList',
    'generatedBadge',
    'geoLocation',
    'hostSpecies',
    'htmlTemplate',
    'lengthCompleteness',
    'link',
    'linkWithMenu',
    'list',
    'percentage',
    'submittingGroup',
    'variantReference',
]);

/**
 * A link to an external tool for the files of a file category whose names match `regex`.
 * With `per: 'file'` (the default) a link is shown next to each matching file, and `__url__` and `__name__` in `url`
 * are replaced with the URL-encoded file URL and name.
 * With `per: 'entry'` one link is shown for all matching files of the entry, sorted by name, and `__url1__`,
 * `__name1__`, `__url2__`, ... refer to the first, second, ... file. If `numberOfFiles` is set, the link is only
 * shown when exactly that many files match (e.g. 2 for paired reads).
 */
export const fileLinkOut = z
    .object({
        name: z.string(),
        url: z.string(),
        regex: z.string().refine(
            (regex) => {
                try {
                    new RegExp(regex);
                    return true;
                } catch {
                    return false;
                }
            },
            { message: 'Invalid regular expression' },
        ),
        per: z.enum(['file', 'entry']).optional(),
        numberOfFiles: z.number().int().positive().optional(),
    })
    .refine((linkOut) => linkOut.numberOfFiles === undefined || linkOut.per === 'entry', {
        message: "numberOfFiles can only be set for linkOuts with per: 'entry'",
    });

export type FileLinkOut = z.infer<typeof fileLinkOut>;

export const customDisplay = z.object({
    type: customDisplayTypes,
    url: z.string().optional(),
    html: z.string().optional(),
    badge: z.array(segmentedMutations).optional(),
    list: z.array(segmentedMutationStrings).optional(),
    displayGroup: z.string().optional(),
    label: z.string().optional(),
    linkMenuItems: z.array(linkMenuItem).optional(),
});

/**
 * RangeOverlapSearch to configure on two fields that together allow to query
 * For an overlap of a search range and a target range
 */
export const rangeOverlapSearch = z.object({
    /**
     * specify rangeName in both (upper and lower) fields to link them later.
     */
    rangeName: z.string(),
    rangeDisplayName: z.string(), // just needed in the 'lower' field technically
    bound: z.enum(['lower', 'upper']),
});

export const metadata = z.object({
    name: z.string(),
    displayName: z.string().optional(),
    type: metadataPossibleTypes,
    definition: z.string().optional(),
    autocomplete: z.boolean().optional(),
    notSearchable: z.boolean().optional(),
    hideInSearchResultsTable: z.boolean().optional(),
    customDisplay: customDisplay.optional(),
    initiallyVisible: z.boolean().optional(),
    hideOnSequenceDetailsPage: z.boolean().optional(),
    header: z.string().optional(),
    rangeSearch: z.boolean().optional(),
    rangeOverlapSearch: rangeOverlapSearch.optional(),
    substringSearch: z.boolean().optional(),
    lineageSearch: z.boolean().optional(),
    hierarchicalSearch: z.boolean().optional(),
    hierarchicalSearchLabel: z.string().optional(),
    columnWidth: z.number().optional(),
    order: z.number().optional(),
    orderOnDetailsPage: z.number().optional(),
    orderInSearchDisplay: z.number().optional(),
    includeInDownloadsByDefault: z.boolean().optional(),
    onlyForReference: z.string().optional(),
    isSequenceFilter: z.boolean().optional(),
    relatesToSegment: z.string().optional(),
    percentage: z.boolean().optional(),
});

export const inputFieldOption = z.object({
    name: z.string(),
});

export const inputField = z.object({
    name: z.string(),
    displayName: z.string().optional(),
    noEdit: z.boolean().optional(),
    required: z.boolean().optional(),
    requiredWhen: z.array(z.string()).optional(),
    definition: z.string().optional(), // Definition, Example and Guidance for submitters
    example: z.union([z.string(), z.number()]).optional(),
    guidance: z.string().optional(),
    desired: z.boolean().optional(),
    options: z.array(inputFieldOption).optional(),
    header: z.string().optional(),
});

export type InputFieldOption = z.infer<typeof inputFieldOption>;
export type InputField = z.infer<typeof inputField>;
export type LinkMenuItem = z.infer<typeof linkMenuItem>;
export type CustomDisplay = z.infer<typeof customDisplay>;
export type CustomDisplayType = z.infer<typeof customDisplayTypes>;
export type Metadata = z.infer<typeof metadata>;
export type MetadataType = z.infer<typeof metadataPossibleTypes>;
export type MutationBadgeData = z.infer<typeof mutationBadgeData>;
export type SegmentedMutations = z.infer<typeof segmentedMutations>;
export type SegmentedMutationStrings = z.infer<typeof segmentedMutationStrings>;

export type MetadataFilter = Metadata & {
    fieldGroup?: string;
    grouped?: false;
    fieldGroupDisplayName?: string;
    isVisible?: boolean;
};

export type GroupedMetadataFilter = {
    name: string;
    groupedFields: MetadataFilter[];
    type: Metadata['type'];
    grouped: true;
    displayName?: string;
    isVisible?: boolean;
    notSearchable?: boolean;
    initiallyVisible?: boolean;
    header?: string;
    isSequenceFilter?: Metadata['isSequenceFilter'];
    relatesToSegment?: Metadata['relatesToSegment'];
    order?: number;
    orderInSearchDisplay?: number;
};

export const linkOut = z.object({
    name: z.string(),
    url: z.string(),
    maxNumberOfRecommendedEntries: z.number().int().positive().optional(),
    /**
     * Optional filter: maps segment name to reference name. When specified, this linkOut is only
     * shown in the tool dropdown when the user has selected a matching reference (or no reference)
     * for each specified segment.
     */
    onlyForReferences: z.record(z.string(), z.string()).optional(),
    /**
     * Optional grouping category for the tool dropdown. LinkOuts with the same category are
     * grouped under a labelled section. LinkOuts without a category appear at the top without
     * a header. Can be set to segment names (e.g. "L", "M", "S") or any label
     * (e.g. "Geographic visualisation", "Sequence analysis").
     */
    category: z.string().optional(),
});

export type LinkOut = z.infer<typeof linkOut>;

export const multiFieldSearch = z.object({
    name: z.string(),
    displayName: z.string(),
    fields: z.array(z.string()),
    orderInSearchDisplay: z.number().optional(),
});

export type MultiFieldSearch = z.infer<typeof multiFieldSearch>;

export const fileCategory = z.object({
    name: z.string(),
    displayName: z.string().optional(),
});

export type FileCategory = z.infer<typeof fileCategory>;

export const outputFileCategory = fileCategory.extend({
    linkOuts: z.array(fileLinkOut).optional(),
});

export const submissionFiles = z.object({
    enabled: z.boolean(),
    categories: z.array(fileCategory).optional(),
});

export const submissionDataTypesSchema = z.object({
    consensusSequences: z.boolean(),
    maxSequencesPerEntry: z.number().int().optional(),
    files: submissionFiles.optional(),
});

export type SubmissionDataTypes = z.infer<typeof submissionDataTypesSchema>;

export const schema = z.object({
    organismName: z.string(),
    image: z.string().optional(),
    files: z.array(outputFileCategory).optional(),
    metadata: z.array(metadata),
    metadataTemplate: z.array(z.string()).optional(),
    inputFields: z.array(inputField),
    tableColumns: z.array(z.string()),
    primaryKey: z.string(),
    defaultOrderBy: z.string(),
    defaultOrder: orderDirection,
    submissionDataTypes: submissionDataTypesSchema,
    loadSequencesAutomatically: z.boolean().optional(),
    richFastaHeaderFields: z.array(z.string()).optional(),
    linkOuts: z.array(linkOut).optional(),
    referenceIdentifierField: z.string().optional(),
    multiFieldSearches: z.array(multiFieldSearch).optional(),
});
export type Schema = z.infer<typeof schema>;

export const instanceConfig = z.object({
    schema,
    referenceGenomes: referenceGenomesSchema,
});
export type InstanceConfig = z.infer<typeof instanceConfig>;

const logoConfig = z.object({
    url: z.string(),
    width: z.number(),
    height: z.number(),
});

const githubSequenceFlaggingConfig = z.object({
    organization: z.string(),
    repository: z.string(),
    issueTemplate: z.string().optional(),
});

const sequenceFlaggingConfig = z.object({
    github: githubSequenceFlaggingConfig,
});
export type SequenceFlaggingConfig = z.infer<typeof sequenceFlaggingConfig>;

export const fileSharingConfig = z.object({
    disableStrictFilenameValidation: z.boolean().default(false),
    maxFileSizeBytes: z.number().optional(),
});
export type FileSharingConfig = z.infer<typeof fileSharingConfig>;

const fieldToDisplay = z.object({
    field: z.string(),
    displayName: z.string(),
});

const seqSetGraphTypes = z.enum(['date', 'category']);
export const seqSetGraph = z.object({
    name: z.string(),
    displayName: z.string(),
    type: seqSetGraphTypes,
    fields: z.array(z.string()),
});
export type SeqSetGraph = z.infer<typeof seqSetGraph>;

export const websiteConfig = z.object({
    accessionPrefix: z.string(),
    organisms: z.record(instanceConfig),
    name: z.string(),
    logo: logoConfig,
    bannerMessage: z.string().optional(),
    bannerMessageURL: z.string().optional(),
    submissionBannerMessage: z.string().optional(),
    submissionBannerMessageURL: z.string().optional(),
    welcomeMessageHTML: z.string().optional().nullable(),
    additionalHeadHTML: z.string().optional(),
    gitHubEditLink: z.string().optional(),
    gitHubMainUrl: z.string().optional(),
    gitHubIssuesUrl: z.string().optional(),
    issuesEmail: z.string().optional(),
    enableSeqSets: z.boolean(),
    seqSetsFieldsToDisplay: z.array(fieldToDisplay).optional(),
    seqSetsGraphs: z.array(seqSetGraph).optional(),
    enableLoginNavigationItem: z.boolean(),
    enableSubmissionNavigationItem: z.boolean(),
    enableSubmissionPages: z.boolean(),
    enableDataUseTerms: z.boolean(),
    fileSharing: fileSharingConfig.optional(),
    readOnlyMode: z.boolean().default(false),
    dataUseTermsAgreementHTML: z.string().optional(),
    sequenceFlagging: sequenceFlaggingConfig.optional(),
    dateFieldForGroupGraph: z.string().nullable(),
});
export type WebsiteConfig = z.infer<typeof websiteConfig>;

export const contactConfig = z.object({
    gitHubIssuesUrl: z.string().optional(),
    issuesEmail: z.string().optional(),
});
export type ContactConfig = z.infer<typeof contactConfig>;

export type FieldValue = string | null | (string | null)[];
export type FieldValueUpdate = [string, FieldValue];

export type FieldValues = {
    accession?: string;
} & Record<string, FieldValue>;
export type SetSomeFieldValues = (...fieldValuesToSet: FieldValueUpdate[]) => void;
export type SetAFieldValue = (fieldName: string, value: string | number | null) => void;

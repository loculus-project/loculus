import { FASTA_IDS_FIELD, SUBMISSION_ID_INPUT_FIELD } from '../../../settings.ts';
import type { PreflightField } from '../Preflight/preflight.ts';

/** The reference sequence of one segment; example sequences are this with a few substitutions. */
export type ExampleReference = { segment: string; sequence: string };

export type ExampleMistakeKind = 'misspelledOption' | 'notAnInteger' | 'notANumber' | 'futureDate';

export type PlantedMistake = {
    kind: ExampleMistakeKind;
    field: string;
    /** Rows as the preflight counts them: the header is row 1, the first entry row 2. */
    rows: number[];
};

export type ExampleDataOptions = {
    count: number;
    /** Share of entries (0 to 1) that get one planted mistake. */
    mistakeShare: number;
    seed?: number;
    idPrefix?: string;
    now?: Date;
};

export type ExampleData = {
    metadataTsv: string;
    /** Undefined if the organism has no reference sequences (it takes no sequences). */
    fasta: string | undefined;
    planted: PlantedMistake[];
};

const AUTHORS = 'Smith, Anna; Perez, Tom J.';
const SUBSTITUTIONS_PER_SEQUENCE = 5;

/** Small seeded PRNG (mulberry32), so a seed gives the same batch every time. */
function random(seed: number) {
    let state = seed >>> 0;
    return () => {
        state = (state + 0x6d2b79f5) >>> 0;
        let t = state;
        t = Math.imul(t ^ (t >>> 15), t | 1);
        t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
        return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
    };
}

type Rng = () => number;
const pick = <T>(rng: Rng, items: readonly T[]): T => items[Math.floor(rng() * items.length)];
const integerBetween = (rng: Rng, low: number, high: number) => low + Math.floor(rng() * (high - low + 1));

function fieldType(field: PreflightField): 'date' | 'int' | 'float' | 'boolean' | undefined {
    const type = field.inputType ?? field.metadataType;
    if (type === 'date' || type === 'int' || type === 'float' || type === 'boolean') return type;
    if (type === undefined && /date$/i.test(field.name)) return 'date';
    return undefined;
}

/** Only required and desired fields are filled, as a careful submitter would. */
function validValue(field: PreflightField, rng: Rng): string | undefined {
    if (field.required !== true && field.desired !== true) return undefined;
    if (field.options !== undefined && field.options.length > 0) return pick(rng, field.options).name;
    if (field.name === 'authors') return AUTHORS;
    switch (fieldType(field)) {
        case 'date':
            return `202${integerBetween(rng, 2, 4)}-0${integerBetween(rng, 1, 9)}-${String(integerBetween(rng, 1, 28)).padStart(2, '0')}`;
        case 'int':
            return String(integerBetween(rng, 1, 100));
        case 'float':
            return (integerBetween(rng, 100, 8999) / 100).toString();
        case 'boolean':
            return pick(rng, ['true', 'false']);
        default:
            return field.example !== undefined && field.required === true ? String(field.example) : undefined;
    }
}

const standardize = (value: string) => value.trim().toLowerCase();

/** Swaps two neighbouring letters inside the value, so that it is close to the original but not an option. */
function misspell(option: string, options: Set<string>): string | undefined {
    for (let i = Math.floor(option.length / 2); i < option.length - 1; i++) {
        const [a, b] = [option[i], option[i + 1]];
        if (a === b || !/[a-z]/i.test(a) || !/[a-z]/i.test(b)) continue;
        const candidate = option.slice(0, i) + b + a + option.slice(i + 2);
        if (!options.has(standardize(candidate))) return candidate;
    }
    return undefined;
}

function mutate(sequence: string, rng: Rng) {
    const bases = sequence.toUpperCase().split('');
    for (let i = 0; i < SUBSTITUTIONS_PER_SEQUENCE && bases.length > 0; i++) {
        const position = Math.floor(rng() * bases.length);
        bases[position] = pick(
            rng,
            ['A', 'C', 'G', 'T'].filter((base) => base !== bases[position]),
        );
    }
    return bases.join('');
}

type Planter = { kind: ExampleMistakeKind; field: PreflightField; value: (row: Record<string, string>) => string };

/** One field per mistake kind, as in real batches where the same mistake repeats across rows. */
function planters(columns: PreflightField[], now: Date): Planter[] {
    const result: Planter[] = [];
    const preferRequired = (fields: PreflightField[]) =>
        [...fields].sort((a, b) => Number(b.required === true) - Number(a.required === true));

    const optionField = preferRequired(columns.filter((f) => (f.options?.length ?? 0) > 0)).find((f) =>
        f.options!.some((o) => misspell(o.name, new Set(f.options!.map((x) => standardize(x.name)))) !== undefined),
    );
    if (optionField) {
        const options = new Set(optionField.options!.map((o) => standardize(o.name)));
        const target = optionField.options!.find((o) => misspell(o.name, options) !== undefined)!.name;
        const typo = misspell(target, options)!;
        result.push({ kind: 'misspelledOption', field: optionField, value: () => typo });
    }
    const intField = columns.find((f) => fieldType(f) === 'int' && f.options === undefined);
    if (intField) {
        result.push({
            kind: 'notAnInteger',
            field: intField,
            value: (row) => `${row[intField.name] || '40'}.5`,
        });
    }
    const floatField = columns.find((f) => fieldType(f) === 'float' && f.options === undefined);
    if (floatField) {
        result.push({ kind: 'notANumber', field: floatField, value: (row) => `${row[floatField.name] || '12'}x` });
    }
    const dateField = preferRequired(columns.filter((f) => fieldType(f) === 'date' && f.options === undefined)).at(0);
    if (dateField) {
        result.push({ kind: 'futureDate', field: dateField, value: () => `${now.getUTCFullYear() + 2}-01-01` });
    }
    return result;
}

/**
 * Generates a batch of example entries for an organism: metadata with valid values for the required fields and
 * the typed or option fields, and sequences made from the reference with a few substitutions. A share of the
 * entries gets one planted mistake each, with one field per kind of mistake.
 */
export function generateExampleData(
    fields: PreflightField[],
    references: ExampleReference[],
    { count, mistakeShare, seed = 1, idPrefix = 'example', now = new Date() }: ExampleDataOptions,
): ExampleData {
    const rng = random(seed);
    const hasFastaIdsField = fields.some((f) => f.name === FASTA_IDS_FIELD);
    const multiSegment = references.length > 1;
    const columns = fields.filter(
        (f) =>
            f.name !== SUBMISSION_ID_INPUT_FIELD &&
            f.name !== FASTA_IDS_FIELD &&
            f.noEdit !== true &&
            validValue(f, random(0)) !== undefined,
    );
    const header = [
        SUBMISSION_ID_INPUT_FIELD,
        ...(hasFastaIdsField && references.length > 0 ? [FASTA_IDS_FIELD] : []),
        ...columns.map((f) => f.name),
    ];

    const width = String(count).length < 3 ? 3 : String(count).length;
    const rows: Record<string, string>[] = [];
    const fasta: string[] = [];
    for (let i = 1; i <= count; i++) {
        const id = `${idPrefix}_${String(i).padStart(width, '0')}`;
        const fastaIds = multiSegment ? references.map(({ segment }) => `${id}_${segment}`) : [id];
        const row: Record<string, string> = { [SUBMISSION_ID_INPUT_FIELD]: id, [FASTA_IDS_FIELD]: fastaIds.join(' ') };
        for (const field of columns) row[field.name] = validValue(field, rng) ?? '';
        rows.push(row);
        references.forEach(({ sequence }, segmentIndex) => {
            fasta.push(`>${fastaIds[segmentIndex]}\n${mutate(sequence, rng)}`);
        });
    }

    const available = planters(columns, now);
    const mistakeCount = available.length === 0 ? 0 : Math.round(count * Math.min(Math.max(mistakeShare, 0), 1));
    const indices = rows.map((_, index) => index);
    for (let i = indices.length - 1; i > 0; i--) {
        const j = Math.floor(rng() * (i + 1));
        [indices[i], indices[j]] = [indices[j], indices[i]];
    }
    const rowsWithMistakes = indices.slice(0, mistakeCount).sort((a, b) => a - b);
    const planted = new Map<ExampleMistakeKind, PlantedMistake>();
    rowsWithMistakes.forEach((rowIndex, i) => {
        const planter = available[i % available.length];
        rows[rowIndex][planter.field.name] = planter.value(rows[rowIndex]);
        const mistake = planted.get(planter.kind) ?? { kind: planter.kind, field: planter.field.name, rows: [] };
        mistake.rows.push(rowIndex + 2);
        planted.set(planter.kind, mistake);
    });

    const metadataTsv = [header, ...rows.map((row) => header.map((name) => row[name] ?? ''))]
        .map((cells) => cells.join('\t'))
        .join('\n');
    return {
        metadataTsv: `${metadataTsv}\n`,
        fasta: references.length > 0 ? `${fasta.join('\n')}\n` : undefined,
        planted: [...planted.values()],
    };
}

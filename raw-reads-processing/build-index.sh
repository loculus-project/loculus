#!/usr/bin/env bash
set -euo pipefail

PATHOPLEXUS_URL="https://pathoplexus.org"
LAPIS_URL="https://lapis.pathoplexus.org"

# kdust threshold above panhuman's c8 (0.80) so 1-bp-mutated (GGAAT)n repeats are dropped
COMPLEXITY_THRESHOLD=0.93

usage() {
    echo "Usage: $0 -o <output-index>" >&2
    exit 2
}

OUTPUT_FILE=""
while getopts ":o:h" opt; do
    case "$opt" in
        o)
            OUTPUT_FILE="$OPTARG"
            ;;
        h)
            usage
            ;;
        :)
            echo "Option -$OPTARG requires an argument." >&2
            usage
            ;;
        \?)
            echo "Unknown option: -$OPTARG" >&2
            usage
            ;;
    esac
done

[[ -n "$OUTPUT_FILE" ]] || {
    echo "Missing required option: -o <output-index>" >&2
    usage
}

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT INT TERM

TEMP_INDEX="$TMP_DIR/deacon_human_kdust_filtered.idx"

mkdir -p "$(dirname "$OUTPUT_FILE")"

curl -fsSL https://objectstorage.uk-london-1.oraclecloud.com/n/lrbvkel2wjot/b/human-genome-bucket/o/deacon/misc/panhuman-1.k31w15c8.idx -o "$TEMP_INDEX"

mapfile -t organisms < <(
    curl -fsSL "${PATHOPLEXUS_URL}/loculus-info" \
    | jq -r '.organisms | keys[]'
)

if [[ ${#organisms[@]} -eq 0 ]]; then
    echo "Error: no organisms returned by ${PATHOPLEXUS_URL}/loculus-info" >&2
    exit 1
fi

# Subtract the viral k-mers from the human index one organism at a time, so that
# we never have to hold the k-mers of all organisms in memory at once.
# Use -w 1 so every k-mer of the consensus sequences is subtracted (if a higher w is
# used this cannot be guaranteed and led e.g. to an mpox clade 1b insertion being
# incorrectly not filtered out). k is taken from the human index.
CURRENT_INDEX="$TEMP_INDEX"
i=0
for organism in "${organisms[@]}"; do
    organism_fasta="$TMP_DIR/${organism}.fasta"
    echo "Downloading ${organism}..." >&2
    curl -fsSL "${LAPIS_URL}/${organism}/sample/unalignedNucleotideSequences?dataUseTerms=OPEN&dataFormat=fasta&compression=zstd&versionStatus=LATEST_VERSION&isRevocation=false" | zstdcat > "$organism_fasta"

    if [[ ! -s "$organism_fasta" ]]; then
        echo "Error: empty FASTA returned for ${organism}." >&2
        exit 1
    fi

    echo "Subtracting ${organism} k-mers from index..." >&2
    next_index="$TMP_DIR/deacon_diffed_${i}.idx"
    deacon index \
        diff "$CURRENT_INDEX" \
        "$organism_fasta" \
        -w 1 \
        -o "$next_index"

    rm -f "$CURRENT_INDEX" "$organism_fasta"
    CURRENT_INDEX="$next_index"
    i=$((i + 1))
done

deacon index \
    filter \
    -c "$COMPLEXITY_THRESHOLD" \
    "$CURRENT_INDEX" \
    -o "$OUTPUT_FILE"

echo "Output written to: $OUTPUT_FILE"
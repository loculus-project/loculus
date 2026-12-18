import type { NewGroup } from '../../types/backend';

export type InsdcGroupFields = {
    bioProjectTitle: string;
    centerName: string;
    assemblyAddress: string;
};

/**
 * How the group's fields show up in INSDC records created by ENA deposition.
 * Keep in sync with ena-submission: `construct_project_set_object` in create_project.py (BioProject title),
 * `center_name` in create_sample.py (BioSample) and `get_address` in call_loculus.py (assembly address).
 */
export const getInsdcGroupFields = (group: NewGroup): InsdcGroupFields => {
    const { groupName, institution, address } = group;

    const joinNonEmpty = (parts: (string | undefined)[]) =>
        parts.filter((part): part is string => part !== undefined && part.trim() !== '').join(', ');
    return {
        bioProjectTitle: `<organism>: Genome sequencing by ${joinNonEmpty([
            groupName,
            institution,
            address.city,
            address.country,
        ])}`,
        centerName: institution,
        assemblyAddress: joinNonEmpty([institution, address.city, address.state, address.country]),
    };
};

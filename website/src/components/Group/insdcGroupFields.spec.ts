import { describe, expect, test } from 'vitest';

import { getInsdcGroupFields } from './insdcGroupFields';
import type { NewGroup } from '../../types/backend';

const group: NewGroup = {
    groupName: 'Virology Lab',
    institution: 'University of Somewhere',
    contactEmail: 'lab@example.com',
    address: {
        line1: '123 Testing Lane',
        line2: 'Building B',
        city: 'Testville',
        state: 'Oregon',
        postalCode: '12345',
        country: 'USA',
    },
};

describe('getInsdcGroupFields', () => {
    test('builds the INSDC fields like ena-submission does', () => {
        expect(getInsdcGroupFields(group)).toEqual({
            bioProjectTitle: '<organism>: Genome sequencing by Virology Lab, University of Somewhere, Testville, USA',
            centerName: 'University of Somewhere',
            assemblyAddress: 'University of Somewhere, Testville, Oregon, USA',
        });
    });

    test('leaves out empty address parts', () => {
        const fields = getInsdcGroupFields({ ...group, address: { ...group.address, state: '' } });
        expect(fields.assemblyAddress).toBe('University of Somewhere, Testville, USA');
    });
});

import { type FC } from 'react';

import { routes } from '../../routes/routes.ts';
import { backendApi } from '../../services/backendApi.ts';
import type { Group, NewGroup } from '../../types/backend.ts';
import { type ClientConfig } from '../../types/runtimeConfig.ts';
import { GroupForm } from '../Group/GroupForm.tsx';
import { withQueryProvider } from '../common/withQueryProvider.tsx';

interface GroupEditFormProps {
    prefetchedGroup: Group;
    clientConfig: ClientConfig;
    accessToken: string;
}

const InnerGroupEditForm: FC<GroupEditFormProps> = ({ prefetchedGroup, clientConfig, accessToken }) => {
    const { groupId, ...groupInfo } = prefetchedGroup;

    const backend = backendApi(clientConfig.backendUrl, accessToken);

    const handleEditGroup = async (group: NewGroup) => {
        const editedGroup = await backend.editGroup({ groupId, ...group });
        return routes.groupOverviewPage(editedGroup.groupId);
    };

    return (
        <GroupForm
            title='Edit group'
            buttonText='Update group'
            onSubmit={handleEditGroup}
            defaultGroupData={groupInfo}
            editingGroupId={groupId}
            getGroups={(name) => backend.getGroups({ name })}
        />
    );
};

export const GroupEditForm = withQueryProvider(InnerGroupEditForm);

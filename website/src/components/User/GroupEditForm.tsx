import { type FC } from 'react';

import { routes } from '../../routes/routes.ts';
import { backendApi } from '../../services/backendApi.ts';
import type { GroupDetails, NewGroup } from '../../types/backend.ts';
import { type ClientConfig } from '../../types/runtimeConfig.ts';
import { GroupForm } from '../Group/GroupForm.tsx';
import { withQueryProvider } from '../common/withQueryProvider.tsx';

interface GroupEditFormProps {
    prefetchedGroupDetails: GroupDetails;
    clientConfig: ClientConfig;
    accessToken: string;
    enableEnaDeposition: boolean;
    instanceName: string;
}

const InnerGroupEditForm: FC<GroupEditFormProps> = ({
    prefetchedGroupDetails,
    clientConfig,
    accessToken,
    enableEnaDeposition,
    instanceName,
}) => {
    const { groupId, ...groupInfo } = prefetchedGroupDetails.group;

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
            enableEnaDeposition={enableEnaDeposition}
            instanceName={instanceName}
        />
    );
};

export const GroupEditForm = withQueryProvider(InnerGroupEditForm);

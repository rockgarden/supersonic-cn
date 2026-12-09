import { request } from '@umijs/max';
import { AgentType, MemoryType, MetricType, ModelType } from './type';
export async function getAgentList(): Promise<AgentType[]> {
  const response = await request<Result<AgentType[]> | AgentType[]>(
    `${process.env.APP_API_BASE_URL}chat/agent/getAgentList`,
  );
  if (Array.isArray(response)) {
    return response;
  }
  if (response.code !== 200 || !Array.isArray(response.data)) {
    throw new Error(response.msg || '获取助理列表失败');
  }
  return response.data;
}

export function saveAgent(agent: AgentType) {
  return request<Result<any>>(`${process.env.APP_API_BASE_URL}chat/agent`, {
    method: agent?.id ? 'PUT' : 'POST',
    data: { ...agent, status: agent.status !== undefined ? agent.status : 1 },
  });
}

export function listAgentVersions(agentId: number) {
  return request<Result<AgentVersion[]>>(`${process.env.APP_API_BASE_URL}chat/agent/versions`, {
    params: { agentId },
  });
}

export function getAgentVersionDetail(agentId: number, version: number) {
  return request<
    Result<{ version: AgentVersion; snapshot: Record<string, any>; diff: Record<string, any> }>
  >(`${process.env.APP_API_BASE_URL}chat/agent/versionDetail`, {
    params: { agentId, version },
  });
}

export function saveAgentDraft(agent: AgentType, version?: number) {
  return request<Result<AgentVersion>>(`${process.env.APP_API_BASE_URL}chat/agent/saveDraft`, {
    method: 'POST',
    params: version ? { version } : undefined,
    data: agent,
  });
}

export function updateAgentNonVersionedFields(agent: Partial<AgentType> & { id: number }) {
  return request<Result<boolean>>(
    `${process.env.APP_API_BASE_URL}chat/agent/updateNonVersionedFields`,
    { method: 'POST', data: agent },
  );
}

export function publishAgentVersion(agentId: number, version: number) {
  return request<Result<boolean>>(`${process.env.APP_API_BASE_URL}chat/agent/publish`, {
    method: 'POST',
    params: { agentId, version },
  });
}

export function rollbackAgentVersion(agentId: number, version: number) {
  return request<Result<boolean>>(`${process.env.APP_API_BASE_URL}chat/agent/rollback`, {
    method: 'POST',
    params: { agentId, version },
  });
}

export type AgentVersion = {
  id: number;
  version: number;
  status: 'draft' | 'active' | 'archived';
  createdBy: string;
  createdAt: string;
};

export type ChatAppVersion = AgentVersion & {
  appKey: string;
  prompt?: string;
  chatModelId?: number;
  enable?: boolean;
  intercept?: boolean;
  resultCorrectionEnabled?: boolean | null;
  temperature?: number | null;
  selfConsistencyNumber?: number | null;
};

export function listChatAppVersions(agentId: number, appKey: string) {
  return request<Result<ChatAppVersion[]>>(`${process.env.APP_API_BASE_URL}chat/chatApp/versions`, {
    params: { agentId, appKey },
  });
}

export function saveChatAppDraft(data: {
  agentId: number;
  appKey: string;
  version?: number;
  prompt?: string;
  chatModelId?: number;
  enable?: boolean;
  intercept?: boolean;
  resultCorrectionEnabled?: boolean | null;
  temperature?: number | null;
  selfConsistencyNumber?: number | null;
}) {
  return request<Result<ChatAppVersion>>(`${process.env.APP_API_BASE_URL}chat/chatApp/saveDraft`, {
    method: 'POST',
    data,
  });
}

export function publishChatAppVersion(agentId: number, appKey: string, version: number) {
  return request<Result<boolean>>(`${process.env.APP_API_BASE_URL}chat/chatApp/publish`, {
    method: 'POST',
    params: { agentId, appKey, version },
  });
}

export function rollbackChatAppVersion(agentId: number, appKey: string, version: number) {
  return request<Result<boolean>>(`${process.env.APP_API_BASE_URL}chat/chatApp/rollback`, {
    method: 'POST',
    params: { agentId, appKey, version },
  });
}

export function deleteAgent(id: number) {
  return request<Result<any>>(`${process.env.APP_API_BASE_URL}chat/agent/${id}`, {
    method: 'DELETE',
  });
}

export function getModelList() {
  return request<Result<ModelType[]>>(
    `${process.env.APP_API_BASE_URL}chat/conf/getDomainDataSetTree`,
    {
      method: 'GET',
    },
  );
}

export function getMetricList(modelId: number) {
  return request<Result<{ list: MetricType[] }>>(
    `${process.env.APP_API_BASE_URL}semantic/metric/queryMetric`,
    {
      method: 'POST',
      data: {
        modelIds: [modelId],
        current: 1,
        pageSize: 2000,
      },
    },
  );
}

export function getMemeoryList(data: {
  agentId: number;
  chatMemoryFilter: any;
  current: number;
  pageSize: number;
}) {
  const { agentId, chatMemoryFilter, current, pageSize } = data;
  return request<Result<{ list: MetricType[] }>>(
    `${process.env.APP_API_BASE_URL}chat/memory/pageMemories`,
    {
      method: 'POST',
      data: {
        ...data,
        chatMemoryFilter: { agentId, ...chatMemoryFilter },
        current,
        pageSize: pageSize || 10,
        sort: 'desc',
        // orderCondition: 'updatedAt',
      },
    },
  );
}

export function saveMemory(data: MemoryType) {
  return request<Result<string>>(`${process.env.APP_API_BASE_URL}chat/memory/updateMemory`, {
    method: 'POST',
    data,
  });
}

export function batchDeleteMemory(ids: number[]) {
  return request<Result<string>>(`${process.env.APP_API_BASE_URL}chat/memory/batchDelete`, {
    method: 'POST',
    data: { ids },
  });
}

export function getToolTypes(): Promise<any> {
  return request(`${process.env.CHAT_API_BASE_URL}agent/getToolTypes`, {
    method: 'GET',
  });
}

export function createMemory(data: any) {
  return request<Result<string>>(`${process.env.APP_API_BASE_URL}chat/memory/createMemory`, {
    method: 'POST',
    data,
  });
}

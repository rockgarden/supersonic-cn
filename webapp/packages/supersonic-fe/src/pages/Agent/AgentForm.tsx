import {
  Alert,
  Form,
  Input,
  InputNumber,
  Button,
  Switch,
  Tabs,
  Select,
  message,
  Space,
  Tooltip,
  Modal,
  Drawer,
  Tag,
} from 'antd';
import MainTitleMark from '@/components/MainTitleMark';
import { AgentType, ChatAppConfig } from './type';
import { useEffect, useRef, useState } from 'react';
import styles from './style.less';
import {
  DeleteOutlined,
  EditOutlined,
  ExclamationCircleOutlined,
  PlusOutlined,
  HistoryOutlined,
  UndoOutlined,
} from '@ant-design/icons';
import { uuid, jsonParse } from '@/utils/utils';
import ToolsSection from './ToolsSection';
import globalStyles from '@/global.less';
import { QuestionCircleOutlined } from '@ant-design/icons';
import SelectTMEPerson from '@/components/SelectTMEPerson';
import { getLlmModelAppList, getLlmList } from '../../services/system';
import MemorySection from './MemorySection';
import PermissionSection from './PermissionSection';
import {
  AgentVersion,
  ChatAppVersion,
  getAgentVersionDetail,
  listAgentVersions,
  listChatAppVersions,
  publishAgentVersion,
  publishChatAppVersion,
  rollbackAgentVersion,
  rollbackChatAppVersion,
  saveAgentDraft,
  saveChatAppDraft,
  updateAgentNonVersionedFields,
} from './service';

const FormItem = Form.Item;

const PROMPT_PROFILE_OPTIONS = [
  { label: '跟随系统全局配置', value: '' },
  { label: '自动按数据集语言识别 (auto)', value: 'auto' },
  { label: '中文 Schema / 语义 (zh-cn)', value: 'zh-cn' },
  { label: '英文 Schema / 语义 (en-us)', value: 'en-us' },
];
const { TextArea } = Input;

const CHAT_APP_PIPELINE_GROUPS: { title: string; description: string; appKeys: string[] }[] = [
  {
    title: '问题理解',
    description: '按需补全多轮对话上下文',
    appKeys: ['REWRITE_MULTI_TURN'],
  },
  {
    title: '意图与问题规划',
    description: '识别查询意图、消歧追问、判断数据范围并按需拆解',
    appKeys: [
      'QUERY_PLANNER',
      'INTENT_ANALYSIS',
      'QUERY_CLARIFICATION',
      'QUERY_DECOMPOSE_NECESSITY',
      'QUERY_DECOMPOSE',
    ],
  },
  {
    title: 'SQL 生成与修正',
    description: '生成语义 SQL，并按需修正语义或物理 SQL',
    appKeys: ['S2SQL_PARSER', 'S2SQL_CORRECTOR', 'PHYSICAL_SQL_CORRECTOR'],
  },
  {
    title: '结果与回答',
    description: '整理查询结果并生成面向用户的回答',
    appKeys: ['DATA_INTERPRETER', 'UNIT_COMPLETION_PARSER'],
  },
];

const CHAT_APP_BRANCH_GROUPS: { title: string; description: string; appKeys: string[] }[] = [
  {
    title: '条件分支',
    description: '只在非数据查询、能力与数据范围咨询或解析异常时触发',
    appKeys: ['SMALL_TALK', 'REWRITE_ERROR_MESSAGE'],
  },
  {
    title: '记忆旁路',
    description: '评估记忆内容，不属于每轮查询的必经步骤',
    appKeys: ['MEMORY_REVIEW'],
  },
];

type Props = {
  editAgent?: AgentType;
  onSaveAgent: (agent: AgentType) => Promise<void>;
  onRefreshAgent: (agentId: number) => Promise<void>;
  onCreateToolBtnClick?: () => void;
};

const getSmallTalkDependencyStatus = (
  chatAppConfig?: Record<string, any>,
  requiresPlanner = true,
) => {
  const smallTalkEnabled = Boolean(chatAppConfig?.SMALL_TALK?.enable);
  const plannerEnabled = Boolean(chatAppConfig?.QUERY_PLANNER?.enable);
  const legacyIntentEnabled = Boolean(chatAppConfig?.INTENT_ANALYSIS?.enable);
  const intentEnabled = plannerEnabled || legacyIntentEnabled;
  const plannerIntercept = chatAppConfig?.QUERY_PLANNER?.intercept;
  const legacyIntercept = chatAppConfig?.INTENT_ANALYSIS?.intercept;
  const interceptEnabled = plannerEnabled
    ? Boolean(plannerIntercept ?? legacyIntercept)
    : Boolean(legacyIntercept);
  const missingModel = smallTalkEnabled && !chatAppConfig?.SMALL_TALK?.chatModelId;
  const missingPlanner = requiresPlanner && smallTalkEnabled && !intentEnabled;
  const missingIntercept = requiresPlanner && smallTalkEnabled && intentEnabled && !interceptEnabled;
  const reasons: string[] = [];
  if (missingModel) {
    reasons.push('尚未为「闲聊与能力引导」选择应用模型');
  }
  if (missingPlanner) {
    reasons.push('未启用「意图与问题规划」（或「意图与需求分析」）');
  } else if (missingIntercept) {
    reasons.push('未开启「拦截非数据查询与超范围问题」开关（若未在系统参数全局开启，则不会路由到此分支）');
  }
  const warningText =
    reasons.length > 0
      ? `当前配置尚未就绪：${reasons.join('；')}。请补齐后再保存以使「闲聊与能力引导」生效。`
      : '';
  return {
    smallTalkEnabled,
    plannerEnabled,
    intentEnabled,
    interceptEnabled,
    missingModel,
    missingPlanner,
    missingIntercept,
    hasDependencyIssue: missingModel || missingPlanner || missingIntercept,
    warningText,
  };
};

const defaultAgentConfig = {
  simpleMode: false,
  debugMode: true,
};

const AgentForm: React.FC<Props> = ({
  editAgent,
  onSaveAgent,
  onRefreshAgent,
  onCreateToolBtnClick,
}) => {
  const [saveLoading, setSaveLoading] = useState(false);
  const [examples, setExamples] = useState<{ id: string; question?: string }[]>([]);
  const [activeKey, setActiveKey] = useState('basic');
  const [modelTypeOptions, setModelTypeOptions] = useState<
    (OptionsItem & { enable: boolean; prompt: string; description: string })[]
  >([]);
  const [llmConfigListOptions, setLlmConfigListOptions] = useState<OptionsItem[]>([]);
  const [currentChatModel, setCurrentChatModel] = useState<string>('');
  const [defaultChatAppConfig, setDefaultChatAppConfig] = useState<ChatAppConfig>({});
  const [systemDefaultPrompts, setSystemDefaultPrompts] = useState<Record<string, string>>({});
  const [agentVersions, setAgentVersions] = useState<AgentVersion[]>([]);
  const [activeAgentVersion, setActiveAgentVersion] = useState<number>();
  const [draftAgentVersion, setDraftAgentVersion] = useState<number>();
  const [versionHistoryVisible, setVersionHistoryVisible] = useState(false);
  const [versionDetail, setVersionDetail] = useState<any>();
  const [chatAppVersions, setChatAppVersions] = useState<ChatAppVersion[]>([]);
  const [selectedChatAppVersion, setSelectedChatAppVersion] = useState<number>();
  const [chatAppVersionHistoryVisible, setChatAppVersionHistoryVisible] = useState(false);
  const [chatAppAction, setChatAppAction] = useState<'save' | 'publish' | 'rollback'>();
  const [formData, setFormData] = useState<any>({
    enableSearch: true,
    modelConfig: {
      timeOut: 60,
      provider: 'OPEN_AI',
      temperature: 0,
    },
    toolConfig: {
      ...defaultAgentConfig,
    },
  });
  const [form] = Form.useForm();
  const smallTalkPrefilledAgentRef = useRef<string | null>(null);
  const watchedChatAppConfig = Form.useWatch('chatAppConfig', form);
  const effectiveChatAppConfig = {
    ...defaultChatAppConfig,
    ...(watchedChatAppConfig || {}),
  };
  const parsedEditTools = jsonParse(editAgent?.toolConfig, {})?.tools;
  const hasDatasetTool = Array.isArray(parsedEditTools)
    ? parsedEditTools.some((tool: any) => tool?.type === 'DATASET')
    : false;
  const requiresPlannerForSmallTalk = !editAgent?.id || hasDatasetTool;
  const smallTalkDependency = getSmallTalkDependencyStatus(
    effectiveChatAppConfig,
    requiresPlannerForSmallTalk,
  );

  useEffect(() => {
    const agentKey = String(editAgent?.id ?? 'new');
    if (smallTalkPrefilledAgentRef.current === agentKey) {
      return;
    }
    if (!defaultChatAppConfig?.SMALL_TALK?.enable || !llmConfigListOptions.length) {
      return;
    }
    // 仅在助理尚未显式保存过 SMALL_TALK 配置时自动预填默认模型，避免覆盖管理员主动清空的操作
    if (editAgent?.chatAppConfig?.SMALL_TALK) {
      smallTalkPrefilledAgentRef.current = agentKey;
      return;
    }
    const existingSmallTalk = form.getFieldValue(['chatAppConfig', 'SMALL_TALK']) || {};
    if (existingSmallTalk.chatModelId) {
      smallTalkPrefilledAgentRef.current = agentKey;
      return;
    }
    const suggestedModelId =
      form.getFieldValue(['chatAppConfig', 'QUERY_PLANNER', 'chatModelId']) ??
      form.getFieldValue(['chatAppConfig', 'S2SQL_PARSER', 'chatModelId']) ??
      llmConfigListOptions[0]?.value;
    if (suggestedModelId !== undefined) {
      form.setFieldsValue({
        chatAppConfig: {
          SMALL_TALK: {
            ...defaultChatAppConfig.SMALL_TALK,
            ...existingSmallTalk,
            chatModelId: suggestedModelId,
          },
        },
      });
    }
    smallTalkPrefilledAgentRef.current = agentKey;
  }, [editAgent?.id, editAgent?.chatAppConfig, defaultChatAppConfig, llmConfigListOptions]);

  const enablePlannerAndIntercept = () => {
    const currentPlanner = form.getFieldValue(['chatAppConfig', 'QUERY_PLANNER']) || {};
    const currentSmallTalk = form.getFieldValue(['chatAppConfig', 'SMALL_TALK']) || {};
    const fallbackModelId =
      currentPlanner.chatModelId ??
      currentSmallTalk.chatModelId ??
      form.getFieldValue(['chatAppConfig', 'S2SQL_PARSER', 'chatModelId']) ??
      llmConfigListOptions[0]?.value;
    const nextChatAppConfig: Record<string, any> = {
      QUERY_PLANNER: {
        ...currentPlanner,
        enable: true,
        intercept: true,
        ...(fallbackModelId !== undefined ? { chatModelId: fallbackModelId } : {}),
      },
    };
    if (!currentSmallTalk.chatModelId && fallbackModelId !== undefined) {
      nextChatAppConfig.SMALL_TALK = {
        ...defaultChatAppConfig.SMALL_TALK,
        ...currentSmallTalk,
        chatModelId: fallbackModelId,
      };
    }
    form.setFieldsValue({
      chatAppConfig: nextChatAppConfig,
    });
    setCurrentChatModel('QUERY_PLANNER');
    message.success('已开启「意图与问题规划」及拦截开关，并补齐默认模型，请确认后保存');
  };

  useEffect(() => {
    if (editAgent) {
      const config = jsonParse(editAgent.toolConfig, {});
      const simpleMode =
        typeof editAgent.visualConfig?.enableSimpleMode === 'boolean'
          ? editAgent.visualConfig.enableSimpleMode
          : config.simpleMode;
      const debugMode =
        typeof editAgent.visualConfig?.showDebugInfo === 'boolean'
          ? editAgent.visualConfig.showDebugInfo
          : config.debugMode;
      const initData = {
        ...editAgent,
        enableSearch: editAgent.enableSearch !== 0,
        enableFeedback: editAgent.enableFeedback === 1,
        toolConfig: {
          ...defaultAgentConfig,
          ...config,
          ...(typeof simpleMode === 'boolean' ? { simpleMode } : {}),
          ...(typeof debugMode === 'boolean' ? { debugMode } : {}),
        },
        visualConfig: {
          ...(editAgent.visualConfig || {}),
          promptProfile: editAgent.visualConfig?.promptProfile || '',
        },
      };

      form.setFieldsValue(initData);
      setFormData(initData);
      if (editAgent.examples) {
        setExamples(editAgent.examples.map((question) => ({ id: uuid(), question })));
      }
    } else {
      form.resetFields();
      const initData = {
        toolConfig: { ...defaultAgentConfig },
        visualConfig: {
          enableSimpleMode: defaultAgentConfig.simpleMode,
          showDebugInfo: defaultAgentConfig.debugMode,
          promptProfile: '',
        },
      };
      form.setFieldsValue(initData);
      setFormData(initData);
    }
    queryModelTypeList(editAgent?.chatAppConfig);
    queryLlmList();
  }, [editAgent]);

  const refreshAgentVersions = async () => {
    if (!editAgent?.id) {
      setAgentVersions([]);
      setActiveAgentVersion(undefined);
      return;
    }
    const { code, data } = await listAgentVersions(editAgent.id);
    if (code === 200 && data) {
      setAgentVersions(data);
      setActiveAgentVersion(data.find((version) => version.status === 'active')?.version);
    }
  };

  const refreshChatAppVersions = async (appKey = currentChatModel) => {
    if (!editAgent?.id || !appKey) {
      setChatAppVersions([]);
      setSelectedChatAppVersion(undefined);
      return;
    }
    const { code, data } = await listChatAppVersions(editAgent.id, appKey);
    if (code === 200 && data) {
      setChatAppVersions(data);
      setSelectedChatAppVersion(data.find((version) => version.status === 'active')?.version);
    }
  };

  useEffect(() => {
    refreshAgentVersions();
  }, [editAgent?.id]);

  useEffect(() => {
    refreshChatAppVersions();
  }, [editAgent?.id, currentChatModel]);

  const queryLlmList = async () => {
    const { code, data } = await getLlmList();
    if (code === 200 && data) {
      const options = data.map((item: { name: string; id: number | string }) => {
        return {
          label: item.name,
          value: item.id,
        };
      });
      setLlmConfigListOptions(options);
    } else {
      message.error('获取模型场景类型失败');
    }
  };
  const queryModelTypeList = async (currentAgentChatConfig: any = {}) => {
    const { code, data } = await getLlmModelAppList();
    if (code === 200 && data) {
      const options = Object.keys(data).map((key: string) => {
        let config = data[key];
        if (currentAgentChatConfig[key]) {
          config = currentAgentChatConfig[key];
        }
        return {
          label: config.name,
          value: key,
          enable: config.enable,
          description: config.description,
          prompt: config.prompt,
        };
      });
      const sqlParserIndex = options.findIndex((item) => item.value === 'S2SQL_PARSER');
      if (sqlParserIndex >= 0) {
        options.splice(0, 0, options.splice(sqlParserIndex, 1)[0]);
      }
      const firstOption = options[0];
      if (firstOption) {
        setCurrentChatModel(firstOption.value);
      }
      const defaultPromptMap = Object.keys(data).reduce(
        (acc: Record<string, string>, key: string) => {
          acc[key] = data[key]?.prompt || '';
          return acc;
        },
        {},
      );
      setSystemDefaultPrompts(defaultPromptMap);
      const initChatModelConfig = Object.keys(data).reduce(
        (modelConfig: ChatAppConfig, key: string) => {
          let config = {
            ...data[key],
            // 新建助理默认留空 prompt，自动跟随系统 .md 模板与提示词语言套件
            prompt: '',
          };
          if (currentAgentChatConfig[key]) {
            config = currentAgentChatConfig[key];
          }
          return {
            ...modelConfig,
            [key]: config,
          };
        },
        {},
      );
      setDefaultChatAppConfig(initChatModelConfig);
      const formData = form.getFieldsValue();
      form.setFieldsValue({
        ...formData,
        chatAppConfig: initChatModelConfig,
      });
      setModelTypeOptions(options);
    } else {
      message.error('获取模型场景类型失败');
    }
  };

  const layout = {
    labelCol: { span: 8 },
    wrapperCol: { span: 16 },
  };

  const onOk = async () => {
    const values = await form.validateFields();
    setSaveLoading(true);
    try {
      const config = jsonParse(editAgent?.toolConfig, {});
      const resolvedSimpleMode = values.toolConfig?.simpleMode === true;
      const resolvedDebugMode = resolvedSimpleMode
        ? false
        : values.toolConfig?.debugMode !== false;
      const agent = {
        id: editAgent?.id,
        ...(editAgent || {}),
        ...values,
        toolConfig: JSON.stringify({
          ...config,
          ...values.toolConfig,
          simpleMode: resolvedSimpleMode,
          debugMode: resolvedDebugMode,
        }) as any,
        visualConfig: {
          ...(editAgent?.visualConfig || {}),
          ...(values.visualConfig || {}),
          enableSimpleMode: resolvedSimpleMode,
          showDebugInfo: resolvedDebugMode,
          promptProfile: values.visualConfig?.promptProfile || '',
        },
        examples: examples.map((example) => example.question),
        enableSearch: values.enableSearch ? 1 : 0,
        // 兼容旧版字段：界面已下线该旧开关，新建默认关闭，已有助理保持原值不变
        enableFeedback: editAgent?.enableFeedback === 1 ? 1 : 0,
        chatAppConfig: Object.keys(defaultChatAppConfig).reduce((mergeConfig, key) => {
          return {
            ...mergeConfig,
            [key]: {
              ...defaultChatAppConfig[key],
              ...(values.chatAppConfig?.[key] ? values.chatAppConfig[key] : {}),
            },
          };
        }, {}),
      };
      const mergedHasDatasetTool = Array.isArray(config?.tools)
        ? config.tools.some((tool: any) => tool?.type === 'DATASET')
        : false;
      const mergedSmallTalkDep = getSmallTalkDependencyStatus(
        agent.chatAppConfig,
        !editAgent?.id || mergedHasDatasetTool,
      );
      if (mergedSmallTalkDep.hasDependencyIssue) {
        message.warning(mergedSmallTalkDep.warningText, 5);
      }
      if (!editAgent?.id) {
        await onSaveAgent?.(agent);
        return;
      }

      const { code: metadataCode } = await updateAgentNonVersionedFields({
        id: editAgent.id,
        admins: values.admins,
        viewers: values.viewers,
        adminOrgs: editAgent.adminOrgs,
        viewOrgs: editAgent.viewOrgs,
        isOpen: editAgent.isOpen,
        examples: examples
          .map((example) => example.question)
          .filter((question): question is string => Boolean(question?.trim())),
      });
      if (metadataCode !== 200) {
        message.error('权限及示例保存失败');
        return;
      }
      const { code, data } = await saveAgentDraft(agent, draftAgentVersion);
      if (code !== 200 || !data) {
        message.error('草稿保存失败');
        return;
      }
      if (data.status === 'active') {
        setDraftAgentVersion(undefined);
        await refreshAgentVersions();
        message.info('配置与当前生效版本一致，无需生成新版本');
        return;
      }
      setDraftAgentVersion(data.version);
      await refreshAgentVersions();
      message.success(`已保存草稿 v${data.version}`);
      Modal.confirm({
        title: `发布 Agent 版本 v${data.version}？`,
        content: '发布后该版本的配置将立即生效。',
        okText: '发布',
        cancelText: '稍后',
        onOk: async () => {
          await publishAgentVersion(editAgent.id!, data.version);
          setDraftAgentVersion(undefined);
          await onRefreshAgent(editAgent.id!);
          await refreshAgentVersions();
          message.success('版本已发布');
        },
      });
    } finally {
      setSaveLoading(false);
    }
  };

  const saveCurrentChatAppDraft = async () => {
    if (!editAgent?.id || !currentChatModel) {
      message.warning('请先保存助理，再维护应用场景版本');
      return;
    }
    setChatAppAction('save');
    try {
      const config = form.getFieldValue(['chatAppConfig', currentChatModel]) || {};
      if (currentChatModel === 'SMALL_TALK' && smallTalkDependency.hasDependencyIssue) {
        message.warning(smallTalkDependency.warningText, 5);
      }
      const existingDraft = chatAppVersions.find(
        (version) => version.version === selectedChatAppVersion && version.status === 'draft',
      );
      const { code, data } = await saveChatAppDraft({
        agentId: editAgent.id,
        appKey: currentChatModel,
        version: existingDraft?.version,
        prompt: config.prompt,
        chatModelId: config.chatModelId,
        enable: config.enable,
        intercept: config.intercept,
        resultCorrectionEnabled:
          config.resultCorrectionEnabled === undefined ? null : config.resultCorrectionEnabled,
        temperature:
          config.temperature === undefined || config.temperature === null
            ? null
            : Number(config.temperature),
        selfConsistencyNumber:
          config.selfConsistencyNumber === undefined || config.selfConsistencyNumber === null
            ? null
            : Math.trunc(Number(config.selfConsistencyNumber)),
      });
      if (code === 200 && data) {
        await refreshChatAppVersions();
        setSelectedChatAppVersion(data.version);
        if (data.status === 'active') {
          message.info('配置与当前生效版本一致，无需生成新版本');
          return;
        }
        message.success(`已保存场景草稿 v${data.version}`);
        Modal.confirm({
          title: `发布场景版本 v${data.version}？`,
          content: '发布后该场景配置将立即生效。',
          okText: '发布',
          cancelText: '稍后',
          onOk: () => publishChatAppVersionByNumber(data.version),
        });
      } else {
        message.error('场景草稿保存失败');
      }
    } finally {
      setChatAppAction(undefined);
    }
  };

  const publishChatAppVersionByNumber = async (version: number) => {
    if (!editAgent?.id || !currentChatModel || !version) {
      return;
    }
    setChatAppAction('publish');
    try {
      const { code, data } = await publishChatAppVersion(editAgent.id, currentChatModel, version);
      if (code !== 200) {
        message.error('场景版本发布失败');
        return;
      }
      await onRefreshAgent(editAgent.id);
      await refreshChatAppVersions();
      if (data === false) {
        message.info('配置与当前生效版本一致，无需生成新版本');
        return;
      }
      message.success('场景版本已发布');
    } finally {
      setChatAppAction(undefined);
    }
  };

  const rollbackChatAppVersionByNumber = async (version: number) => {
    if (!editAgent?.id || !currentChatModel || !version) {
      return;
    }
    setChatAppAction('rollback');
    try {
      const { code } = await rollbackChatAppVersion(editAgent.id, currentChatModel, version);
      if (code !== 200) {
        message.error('场景版本回滚失败');
        return;
      }
      await onRefreshAgent(editAgent.id);
      await refreshChatAppVersions();
      message.success('场景版本已回滚');
    } finally {
      setChatAppAction(undefined);
    }
  };

  const editChatAppDraft = (version: ChatAppVersion) => {
    setSelectedChatAppVersion(version.version);
    form.setFieldsValue({
      chatAppConfig: {
        [currentChatModel]: {
          ...form.getFieldValue(['chatAppConfig', currentChatModel]),
          prompt: version.prompt,
          chatModelId: version.chatModelId,
          enable: version.enable,
          intercept: version.intercept,
          resultCorrectionEnabled: version.resultCorrectionEnabled ?? null,
          temperature: version.temperature ?? null,
          selfConsistencyNumber: version.selfConsistencyNumber ?? null,
        },
      },
    });
    setFormData({
      ...form.getFieldsValue(),
      chatAppConfig: {
        ...form.getFieldValue('chatAppConfig'),
        [currentChatModel]: {
          ...form.getFieldValue(['chatAppConfig', currentChatModel]),
          prompt: version.prompt,
          chatModelId: version.chatModelId,
          enable: version.enable,
          intercept: version.intercept,
          resultCorrectionEnabled: version.resultCorrectionEnabled ?? null,
          temperature: version.temperature ?? null,
          selfConsistencyNumber: version.selfConsistencyNumber ?? null,
        },
      },
    });
    setChatAppVersionHistoryVisible(false);
  };

  const showVersionDetail = async (version: number) => {
    if (!editAgent?.id) {
      return;
    }
    const { code, data } = await getAgentVersionDetail(editAgent.id, version);
    if (code === 200) {
      setVersionDetail(data);
    }
  };

  const defaultTips = [
    '自定义提示词模板可嵌入以下变量，将由系统自动进行替换：',
    '-{{exemplar}} :替换成few-shot示例，示例个数由系统配置',
    '-{{question}} :替换成用户问题，拼接了一定的补充信息',
    '-{{schema}} :替换成数据语义信息，根据用户问题映射而来',
  ];

  const getPromptVariableTips = (appKey: string) => {
    if (appKey === 'S2SQL_CORRECTOR') {
      return [
        '自定义提示词模板可嵌入以下变量，将由系统自动进行替换：',
        '-{{question}} :替换成当前用户问题',
        '-{{schema}} :替换成数据集语义信息（含 SideInfo 时间与上下文补充信息）',
        '-{{sql}} :替换成待审查与修正的语义 SQL（也兼容 {{inputSql}} / {{input_sql}}）',
        '-{{sideInfo}} :替换成附加上下文信息（如 CurrentDate、LatestDataTime、术语等）',
        '-{{currentDate}} :替换成当前日期（YYYY-MM-DD）',
      ];
    }
    if (appKey === 'PHYSICAL_SQL_CORRECTOR') {
      return [
        '自定义提示词模板可嵌入以下变量，将由系统自动进行替换：',
        '-{{question}} :替换成当前用户问题',
        '-{{sql}} :替换成待优化的物理执行 SQL',
      ];
    }
    if (appKey === 'MEMORY_REVIEW') {
      return [
        '自定义提示词模板可嵌入以下变量，将由系统自动进行替换：',
        '-{{question}} :替换成记忆对应的用户问题',
        '-{{schema}} :替换成记忆对应的 Schema 语义信息',
        '-{{side_info}} :替换成补充上下文信息（如 CurrentDate、LatestDataTime、领域术语等）',
        '-{{sql}} :替换成待评估的语义 SQL（S2SQL）',
        '输出格式要求：opinion=POSITIVE,comment=简短评语（或 opinion=NEGATIVE,comment=简短评语，也兼容 JSON 格式）',
      ];
    }
    return defaultTips;
  };

  const isCorrectorMissingModel = (appKey: string) =>
    (appKey === 'S2SQL_CORRECTOR' || appKey === 'PHYSICAL_SQL_CORRECTOR') &&
    Boolean(effectiveChatAppConfig?.[appKey]?.enable) &&
    !effectiveChatAppConfig?.[appKey]?.chatModelId;

  const isMemoryReviewMissingModel = (appKey: string) =>
    appKey === 'MEMORY_REVIEW' &&
    Boolean(effectiveChatAppConfig?.[appKey]?.enable) &&
    !effectiveChatAppConfig?.[appKey]?.chatModelId;

  const renderChatAppScene = (item: (typeof modelTypeOptions)[number]) => (
    <div
      key={item.value}
      className={`${styles.pipelineScene} ${
        currentChatModel === item.value ||
        (item.value === 'QUERY_PLANNER' &&
          [
            'INTENT_ANALYSIS',
            'QUERY_CLARIFICATION',
            'QUERY_DECOMPOSE_NECESSITY',
            'QUERY_DECOMPOSE',
          ].includes(
            currentChatModel,
          )) ||
        (item.value === 'QUERY_DECOMPOSE' && currentChatModel === 'QUERY_DECOMPOSE_NECESSITY')
          ? styles.pipelineSceneActive
          : ''
      }`}
      onClick={() => setCurrentChatModel(String(item.value))}
    >
      <div className={styles.pipelineSceneName}>
        <span>{item.label}</span>
        <Tooltip title={item.description}>
          <QuestionCircleOutlined />
        </Tooltip>
        {item.value === 'SMALL_TALK' && smallTalkDependency.hasDependencyIssue && (
          <Tooltip title={smallTalkDependency.warningText}>
            <ExclamationCircleOutlined style={{ color: '#faad14' }} />
          </Tooltip>
        )}
        {isCorrectorMissingModel(String(item.value)) && (
          <Tooltip title="已开启该修正场景，但尚未选择应用模型，运行时将自动跳过">
            <ExclamationCircleOutlined style={{ color: '#faad14' }} />
          </Tooltip>
        )}
        {isMemoryReviewMissingModel(String(item.value)) && (
          <Tooltip title="已开启「记忆启用评估」，但尚未选择应用模型，定时评估将自动安全跳过">
            <ExclamationCircleOutlined style={{ color: '#faad14' }} />
          </Tooltip>
        )}
      </div>
      <FormItem
        name={['chatAppConfig', item.value, 'enable']}
        valuePropName="checked"
        style={{ marginBottom: 0 }}
      >
        <Switch size="small" />
      </FormItem>
    </div>
  );

  const getChatAppScenes = (appKeys: string[]) =>
    appKeys.reduce<(typeof modelTypeOptions)[number][]>((scenes, appKey) => {
      const scene = modelTypeOptions.find((item) => item.value === appKey);
      if (scene) {
        scenes.push(scene);
      }
      return scenes;
    }, []);

  const assignedAppKeys = new Set([
    ...CHAT_APP_PIPELINE_GROUPS.flatMap((group) => group.appKeys),
    ...CHAT_APP_BRANCH_GROUPS.flatMap((group) => group.appKeys),
  ]);
  const ungroupedChatApps = modelTypeOptions.filter(
    (item) => !assignedAppKeys.has(String(item.value)),
  );
  const selectedChatApp = modelTypeOptions.find((item) => item.value === currentChatModel);
  const isDecomposeNecessityConfig = currentChatModel === 'QUERY_DECOMPOSE_NECESSITY';

  const formTabList = [
    {
      label: '基本信息',
      key: 'basic',
      children: (
        <div className={styles.agentFormContainer}>
          <div className={styles.versionedFields}>
            <FormItem
              name="name"
              label="名称"
              rules={[{ required: true, message: '请输入助理名称' }]}
            >
              <Input placeholder="请输入助理名称" />
            </FormItem>
            <FormItem name="enableSearch" label="开启输入联想" valuePropName="checked" htmlFor="">
              <Switch />
            </FormItem>
            <FormItem
              name={['toolConfig', 'simpleMode']}
              label="开启精简模式"
              tooltip="精简模式下不可调整查询条件、不显示调试信息、不显示可视化组件"
              valuePropName="checked"
              htmlFor=""
            >
              <Switch />
            </FormItem>
            <FormItem
              name={['toolConfig', 'debugMode']}
              label="开启调试信息"
              hidden={formData?.toolConfig?.simpleMode === true}
              tooltip="包含问答处理流水线各节点耗时、Prompt/响应、Schema映射、SQL演化与执行明细"
              valuePropName="checked"
              htmlFor=""
            >
              <Switch />
            </FormItem>
            <FormItem
              name={['visualConfig', 'promptProfile']}
              label="提示词语言套件"
              tooltip="控制未自定义提示词的场景加载哪套语言模板；选择「自动按数据集语言识别」时，将根据数据集名称、指标和维度语言自动选择中文(zh-cn)或英文(en-us)模板"
            >
              <Select options={PROMPT_PROFILE_OPTIONS} placeholder="跟随系统全局配置" />
            </FormItem>
            <FormItem name="description" label="描述">
              <TextArea placeholder="请输入助理描述" />
            </FormItem>
          </div>
          <div className={styles.nonVersionedFields}>
            <FormItem
              name="admins"
              label="管理员"
              // rules={[{ required: true, message: '请设定数据库连接管理者' }]}
            >
              <SelectTMEPerson placeholder="请邀请团队成员" />
            </FormItem>
            <FormItem tooltip="选择用户后，该助理只对所选用户可见" name="viewers" label="使用者">
              <SelectTMEPerson placeholder="请邀请团队成员" />
            </FormItem>
            <FormItem name="examples" label="示例问题">
              <div className={styles.paramsSection}>
                {examples.map((example) => {
                  const { id, question } = example;
                  return (
                    <div className={styles.filterRow} key={id}>
                      <Input
                        placeholder="示例问题"
                        value={question}
                        className={styles.questionExample}
                        onChange={(e) => {
                          example.question = e.target.value;
                          setExamples([...examples]);
                        }}
                        allowClear
                      />
                      <DeleteOutlined
                        onClick={() => {
                          setExamples(examples.filter((item) => item.id !== id));
                        }}
                      />
                    </div>
                  );
                })}
                <Button
                  onClick={() => {
                    setExamples([...examples, { id: uuid() }]);
                  }}
                >
                  <PlusOutlined />
                  新增示例问题
                </Button>
              </div>
            </FormItem>
          </div>
        </div>
      ),
    },
    {
      label: '问答配置',
      key: 'modelConfig',
      children: (
        <div
          className={styles.agentFormContainer}
          style={{ width: '100%', maxWidth: '1200px', marginTop: 20 }}
        >
          <div className={styles.pipelineTitle}>
            <Space>
              问答处理流水线 <MainTitleMark />
            </Space>
            <span className={styles.pipelineHint}>
              按阶段配置，条件能力按需触发，并非每轮必经。
            </span>
          </div>
          <div className={styles.pipelineLayout}>
            <div className={styles.pipelineNavigation}>
              {CHAT_APP_PIPELINE_GROUPS.map((group, index) => {
                const scenes = getChatAppScenes(group.appKeys);
                if (!scenes.length) {
                  return null;
                }
                const hasDecompositionDependency =
                  scenes.some((item) => item.value === 'QUERY_DECOMPOSE_NECESSITY') &&
                  scenes.some((item) => item.value === 'QUERY_DECOMPOSE');
                const decompositionScene = scenes.find((item) => item.value === 'QUERY_DECOMPOSE');
                const necessityScene = scenes.find(
                  (item) => item.value === 'QUERY_DECOMPOSE_NECESSITY',
                );
                const plannerScene = scenes.find((item) => item.value === 'QUERY_PLANNER');
                return (
                  <section className={styles.pipelineStage} key={group.title}>
                    <div className={styles.pipelineStageHeader}>
                      <span className={styles.pipelineStageNumber}>{`0${index + 1}`}</span>
                      <div>
                        <div className={styles.pipelineStageTitle}>{group.title}</div>
                        <div className={styles.pipelineStageDescription}>{group.description}</div>
                      </div>
                    </div>
                    {plannerScene ? (
                      <div className={styles.pipelineDependencyFlow}>
                        <div className={styles.pipelineDependencyItem}>
                          {renderChatAppScene(plannerScene)}
                          <div className={`${styles.pipelineDependencyAdvanced} ${styles.pipelinePlannerAdvanced}`}>
                            <span>主开关关闭时，仍遵循旧场景配置。</span>
                            {scenes
                              .filter((item) => item.value !== 'QUERY_PLANNER')
                              .map((item) => (
                                <Button
                                  key={item.value}
                                  type="link"
                                  size="small"
                                  className={styles.pipelineAdvancedButton}
                                  onClick={() => setCurrentChatModel(String(item.value))}
                                >
                                  {item.label}配置
                                </Button>
                              ))}
                          </div>
                        </div>
                      </div>
                    ) : hasDecompositionDependency && decompositionScene && necessityScene ? (
                      <div className={styles.pipelineDependencyFlow}>
                        <div className={styles.pipelineDependencyItem}>
                          {renderChatAppScene(decompositionScene)}
                          <div className={styles.pipelineDependencyAdvanced}>
                            <span>自动执行必要性判断，必要时再拆解</span>
                            <Button
                              type="link"
                              size="small"
                              className={styles.pipelineAdvancedButton}
                              onClick={() => setCurrentChatModel(String(necessityScene.value))}
                            >
                              高级配置
                            </Button>
                          </div>
                        </div>
                      </div>
                    ) : (
                      <div className={styles.pipelineStageScenes}>
                        {scenes.map(renderChatAppScene)}
                      </div>
                    )}
                  </section>
                );
              })}
              <div className={styles.pipelineBranches}>
                <div className={styles.pipelineBranchesTitle}>分支与旁路</div>
                {CHAT_APP_BRANCH_GROUPS.map((group) => {
                  const scenes = getChatAppScenes(group.appKeys);
                  if (!scenes.length) {
                    return null;
                  }
                  return (
                    <section className={styles.pipelineBranchGroup} key={group.title}>
                      <div className={styles.pipelineBranchTitle}>{group.title}</div>
                      <div className={styles.pipelineStageDescription}>{group.description}</div>
                      <div className={styles.pipelineStageScenes}>
                        {scenes.map(renderChatAppScene)}
                      </div>
                    </section>
                  );
                })}
                {ungroupedChatApps.length > 0 && (
                  <section className={styles.pipelineBranchGroup}>
                    <div className={styles.pipelineBranchTitle}>其他场景</div>
                    <div className={styles.pipelineStageScenes}>
                      {ungroupedChatApps.map(renderChatAppScene)}
                    </div>
                  </section>
                )}
              </div>
            </div>
            <div className={styles.pipelineEditor}>
              <div className={styles.pipelineEditorHeader}>
                <div className={styles.pipelineEditorTitle}>
                  {isDecomposeNecessityConfig
                    ? '拆解必要性判定 · 高级配置'
                    : selectedChatApp?.label || '场景配置'}
                </div>
                <div className={styles.pipelineStageDescription}>
                  {isDecomposeNecessityConfig
                    ? '必要性判断会随多数据集问题拆解自动执行；此处用于自定义判定提示词。'
                    : selectedChatApp?.description || '选择左侧场景查看并编辑配置'}
                </div>
              </div>
              {modelTypeOptions.map((item) => {
                return (
                  <div
                    key={`setting-${item.value}`}
                    style={{
                      display: currentChatModel === item.value ? 'block' : 'none',
                    }}
                  >
                    {isCorrectorMissingModel(String(item.value)) && (
                      <Alert
                        type="warning"
                        showIcon
                        style={{ marginBottom: 16 }}
                        message="尚未选择应用模型"
                        description="当前修正场景已开启，但未绑定应用模型；运行时将自动安全跳过，请在下方选择应用模型后保存。"
                      />
                    )}
                    {isMemoryReviewMissingModel(String(item.value)) && (
                      <Alert
                        type="warning"
                        showIcon
                        style={{ marginBottom: 16 }}
                        message="尚未选择应用模型"
                        description="「记忆启用评估」已开启，但未绑定应用模型；后台定时评估将自动安全跳过，请在下方选择应用模型并发布生效。"
                      />
                    )}
                    {item.value === 'SMALL_TALK' && smallTalkDependency.smallTalkEnabled && (
                      <Alert
                        type={smallTalkDependency.hasDependencyIssue ? 'warning' : 'info'}
                        showIcon
                        style={{ marginBottom: 16 }}
                        message={
                          smallTalkDependency.hasDependencyIssue
                            ? '配置尚未就绪'
                            : '闲聊与能力引导已就绪'
                        }
                        description={
                          smallTalkDependency.hasDependencyIssue
                            ? smallTalkDependency.warningText
                            : requiresPlannerForSmallTalk
                            ? '已配置应用模型并开启「意图与问题规划」及拦截开关，非数据查询和助理能力/数据范围咨询将自动进入此分支回复。'
                            : '当前助理未绑定数据集工具，用户对话将直接进入此分支回复。'
                        }
                        action={
                          smallTalkDependency.missingPlanner ||
                          smallTalkDependency.missingIntercept ? (
                            <Space direction="vertical" size={4}>
                              <Button
                                size="small"
                                type="primary"
                                onClick={enablePlannerAndIntercept}
                              >
                                一键开启
                              </Button>
                              <Button
                                size="small"
                                onClick={() => setCurrentChatModel('QUERY_PLANNER')}
                              >
                                前往配置
                              </Button>
                            </Space>
                          ) : undefined
                        }
                      />
                    )}
                    {(item.value === 'INTENT_ANALYSIS' || item.value === 'QUERY_PLANNER') && (
                      <FormItem
                        name={['chatAppConfig', item.value, 'intercept']}
                        label="拦截非数据查询与超范围问题"
                        valuePropName="checked"
                        tooltip="开启后直接拦截非数据查询或超出数据范围的问题；若同时开启「闲聊与能力引导」，非数据查询及能力/数据范围咨询将交由其回复。未设置时按旧意图场景和全局参数回退。"
                      >
                        <Switch />
                      </FormItem>
                    )}
                    {item.value === 'DATA_INTERPRETER' && (
                      <FormItem
                        name={['chatAppConfig', item.value, 'resultCorrectionEnabled']}
                        label="执行结果异常自动修正"
                        getValueProps={(value) => ({
                          value:
                            value === true
                              ? 'ENABLED'
                              : value === false
                              ? 'DISABLED'
                              : 'FOLLOW_GLOBAL',
                        })}
                        getValueFromEvent={(val) =>
                          val === 'ENABLED' ? true : val === 'DISABLED' ? false : null
                        }
                        tooltip="与「系统设置 → 查询执行配置 → 运行模式」三态联动：系统为 OFF 时全局熔断关闭；系统为 AGENT_OPT_IN 时仅此处选「开启」的助理生效（单助理灰度）；系统为 ON 时默认开启，选「关闭」可单独禁用本助理。"
                      >
                        <Select
                          options={[
                            { label: '跟随全局设置（默认）', value: 'FOLLOW_GLOBAL' },
                            { label: '开启（支持单助理灰度）', value: 'ENABLED' },
                            { label: '关闭（禁用本助理自动修正）', value: 'DISABLED' },
                          ]}
                        />
                      </FormItem>
                    )}
                    {item.value === 'QUERY_PLANNER' && (
                      <FormItem
                        label="歧义澄清追问"
                        tooltip="在生成 SQL 前基于召回 Schema 检测多指标/口径/时间/数据集冲突并向用户发起结构化追问。点击右侧前往子场景独立开启并自定义提示词。"
                      >
                        <Space>
                          <Tag
                            color={
                              effectiveChatAppConfig?.QUERY_CLARIFICATION?.enable
                                ? 'processing'
                                : 'default'
                            }
                          >
                            {effectiveChatAppConfig?.QUERY_CLARIFICATION?.enable
                              ? '已开启'
                              : '未开启'}
                          </Tag>
                          <Button
                            type="link"
                            size="small"
                            style={{ padding: 0 }}
                            onClick={() => setCurrentChatModel('QUERY_CLARIFICATION')}
                          >
                            前往配置
                          </Button>
                        </Space>
                      </FormItem>
                    )}
                    {item.value === 'QUERY_CLARIFICATION' && (
                      <FormItem
                        name={['chatAppConfig', item.value, 'enable']}
                        label="启用歧义澄清追问"
                        valuePropName="checked"
                        tooltip="开启后，在生成 SQL 前会基于已召回的 Schema 检测高风险语义歧义（如多指标/维度/时间口径/数据集冲突），并向用户发起选项化追问；模型留空时继承「意图与问题规划」主模型。"
                      >
                        <Switch />
                      </FormItem>
                    )}
                    {(item.value === 'INTENT_ANALYSIS' || item.value === 'QUERY_DECOMPOSE') && (
                      <FormItem
                        name={['chatAppConfig', item.value, 'enable']}
                        label="启用场景 / 高级覆盖"
                        valuePropName="checked"
                      >
                        <Switch />
                      </FormItem>
                    )}
                    {item.value === 'QUERY_DECOMPOSE_NECESSITY' && (
                      <FormItem
                        name={['chatAppConfig', item.value, 'enable']}
                        label="使用自定义判定提示词"
                        valuePropName="checked"
                        tooltip="关闭后仍会执行必要性判断，但使用系统内置提示词。"
                      >
                        <Switch />
                      </FormItem>
                    )}
                    <FormItem
                      name={['chatAppConfig', item.value, 'chatModelId']}
                      label="应用模型"
                      tooltip={item.description}
                    >
                      <Select
                        allowClear={[
                          'INTENT_ANALYSIS',
                          'QUERY_CLARIFICATION',
                          'QUERY_DECOMPOSE',
                          'QUERY_DECOMPOSE_NECESSITY',
                          'SMALL_TALK',
                        ].includes(String(item.value))}
                        placeholder={
                          item.value === 'SMALL_TALK'
                            ? '请选择用于生成回复的应用模型'
                            : [
                                'INTENT_ANALYSIS',
                                'QUERY_CLARIFICATION',
                                'QUERY_DECOMPOSE',
                                'QUERY_DECOMPOSE_NECESSITY',
                              ].includes(String(item.value))
                            ? '留空时继承主规划/拆解模型'
                            : ''
                        }
                        options={llmConfigListOptions}
                      />
                    </FormItem>
                    {item.value === 'S2SQL_PARSER' && (
                      <>
                        <FormItem
                          name={['chatAppConfig', item.value, 'selfConsistencyNumber']}
                          label="self-consistency 执行个数（可选覆盖）"
                          tooltip="留空时继承系统设置的全局默认值；设为大于 1（如 3～5）时，将多次并发生成 S2SQL 并通过多路投票选出最优结果，Token 消耗约为设定值的对应倍数。"
                        >
                          <InputNumber
                            min={1}
                            max={10}
                            step={1}
                            precision={0}
                            style={{ width: '100%' }}
                            placeholder="留空则继承系统设置的全局默认值"
                          />
                        </FormItem>
                        {Number(watchedChatAppConfig?.[item.value]?.selfConsistencyNumber) > 1 && (
                          <div
                            style={{
                              marginTop: -12,
                              marginBottom: 16,
                              padding: '8px 12px',
                              borderRadius: 6,
                              backgroundColor: '#fffbeb',
                              border: '1px solid #fde68a',
                              color: '#92400e',
                              fontSize: 12,
                              lineHeight: '20px',
                            }}
                          >
                            已为当前助理开启{' '}
                            {Number(watchedChatAppConfig?.[item.value]?.selfConsistencyNumber)}{' '}
                            路投票选优：多路投票需依赖采样差异，若缺少多样 few-shot 样例且
                            Temperature 为 0，多次输出可能一致，建议将下方 Temperature 设为
                            0.2～0.5；同时 Token 消耗约为设定值的{' '}
                            {Number(watchedChatAppConfig?.[item.value]?.selfConsistencyNumber)} 倍。
                          </div>
                        )}
                        <FormItem
                          name={['chatAppConfig', item.value, 'temperature']}
                          label="Temperature（可选覆盖）"
                          tooltip="留空时继承所选大模型连接的默认 Temperature；开启多路 self-consistency（> 1）且缺少多样 few-shot 样例时，建议在此单独设为 0.2～0.5，不影响其他步骤。"
                        >
                          <InputNumber
                            min={0}
                            max={1}
                            step={0.1}
                            precision={2}
                            style={{ width: '100%' }}
                            placeholder="留空则继承所选大模型的默认 Temperature"
                          />
                        </FormItem>
                      </>
                    )}
                    {item.value !== 'QUERY_PLANNER' && (() => {
                      const currentPromptValue =
                        watchedChatAppConfig?.[item.value]?.prompt ?? '';
                      const sysDefaultPrompt = systemDefaultPrompts[item.value] || '';
                      const isFollowingSystem =
                        !currentPromptValue.trim() ||
                        (Boolean(sysDefaultPrompt) && currentPromptValue === sysDefaultPrompt);
                      const setPromptValue = (nextPrompt: string) => {
                        const curItem = form.getFieldValue(['chatAppConfig', item.value]) || {};
                        form.setFieldsValue({
                          chatAppConfig: {
                            [item.value]: {
                              ...curItem,
                              prompt: nextPrompt,
                            },
                          },
                        });
                      };
                      return (
                        <FormItem>
                          <div className={styles.promptToolbar}>
                            <Space size={6} align="center">
                              <span className={styles.promptLabel}>提示词模板</span>
                              <Tooltip
                                overlayInnerStyle={{ width: 400 }}
                                title={
                                  <>
                                    {getPromptVariableTips(String(item.value)).map((tip) => (
                                      <div key={tip}>{tip}</div>
                                    ))}
                                  </>
                                }
                              >
                                <QuestionCircleOutlined className={styles.promptHelpIcon} />
                              </Tooltip>
                              <Tag
                                color={isFollowingSystem ? 'green' : 'blue'}
                                style={{ marginRight: 0 }}
                              >
                                {isFollowingSystem ? '跟随系统默认' : '已自定义覆盖'}
                              </Tag>
                            </Space>
                            {currentPromptValue.trim() ? (
                              <Button
                                size="small"
                                icon={<UndoOutlined />}
                                onClick={() => setPromptValue('')}
                              >
                                恢复跟随系统默认
                              </Button>
                            ) : (
                              sysDefaultPrompt && (
                                <Button
                                  size="small"
                                  icon={<EditOutlined />}
                                  onClick={() => setPromptValue(sysDefaultPrompt)}
                                >
                                  载入系统模板并自定义
                                </Button>
                              )
                            )}
                          </div>
                          <FormItem name={['chatAppConfig', item.value, 'prompt']} noStyle>
                            <Input.TextArea
                              style={{ minHeight: 600 }}
                              placeholder="留空即跟随系统默认模板（随提示词语言套件与外部 .md 热重载自动生效）；如需为当前助理单独定制，请直接输入或点击上方「载入系统模板并自定义」。"
                            />
                          </FormItem>
                        </FormItem>
                      );
                    })()}
                  </div>
                );
              })}
            </div>
          </div>
        </div>
      ),
    },
    {
      label: '工具配置',
      key: 'tools',
      children: <ToolsSection currentAgent={editAgent} onSaveAgent={onSaveAgent} />,
    },
    {
      label: '记忆管理',
      key: 'memory',
      children: <MemorySection agentId={editAgent?.id} />,
    },
    {
      label: '权限管理',
      key: 'permissonSetting',
      children: <PermissionSection currentAgent={editAgent} onSaveAgent={onSaveAgent} />,
    },
  ];

  const activeChatAppVersion = chatAppVersions.find((version) => version.status === 'active');

  return (
    <Form
      {...layout}
      form={form}
      initialValues={formData}
      onValuesChange={(value, values) => {
        setFormData(values);
      }}
      className={globalStyles.supersonicForm}
    >
      <Tabs
        tabBarExtraContent={
          <Space>
            {activeKey !== 'memory' &&
              activeKey !== 'permissonSetting' &&
              activeKey !== 'modelConfig' &&
              !(activeKey === 'basic' && editAgent?.id) && (
                <Button
                  type="primary"
                  loading={saveLoading}
                  onClick={() => {
                    onOk();
                  }}
                >
                  {editAgent?.id ? '保存草稿' : '保 存'}
                </Button>
              )}
            {activeKey === 'basic' && editAgent?.id && (
              <div className={styles.versionActions}>
                <Button className={styles.versionActionButton} loading={saveLoading} onClick={onOk}>
                  保存草稿
                </Button>
                <span className={styles.versionActionDivider} aria-hidden="true" />
                <Button
                  className={styles.versionActionButton}
                  icon={<HistoryOutlined />}
                  onClick={() => {
                    setVersionHistoryVisible(true);
                    setVersionDetail(undefined);
                    refreshAgentVersions();
                  }}
                >
                  当前生效版本：{activeAgentVersion ? `v${activeAgentVersion}` : '未发布'}
                </Button>
              </div>
            )}
            {activeKey === 'modelConfig' && editAgent?.id && (
              <div className={styles.versionActions}>
                <Button
                  className={styles.versionActionButton}
                  loading={chatAppAction === 'save'}
                  disabled={Boolean(chatAppAction)}
                  onClick={saveCurrentChatAppDraft}
                >
                  保存草稿
                </Button>
                <span className={styles.versionActionDivider} aria-hidden="true" />
                <Button
                  className={styles.versionActionButton}
                  icon={<HistoryOutlined />}
                  disabled={Boolean(chatAppAction)}
                  onClick={() => {
                    setChatAppVersionHistoryVisible(true);
                    refreshChatAppVersions();
                  }}
                >
                  当前生效版本：
                  {activeChatAppVersion ? `v${activeChatAppVersion.version}` : '未发布'}
                </Button>
              </div>
            )}
            {activeKey === 'tools' && (
              <Button
                type="primary"
                onClick={() => {
                  onCreateToolBtnClick?.();
                }}
              >
                <PlusOutlined /> 新增工具
              </Button>
            )}
          </Space>
        }
        defaultActiveKey="basic"
        activeKey={activeKey}
        onChange={(key) => {
          setActiveKey(key);
        }}
        items={formTabList}
      />
      <Drawer
        title="Agent 版本历史"
        width={720}
        open={versionHistoryVisible}
        onClose={() => setVersionHistoryVisible(false)}
      >
        <Space direction="vertical" style={{ width: '100%' }}>
          <div>当前生效版本：{activeAgentVersion ? `v${activeAgentVersion}` : '尚无发布版本'}</div>
          {agentVersions.map((version) => (
            <div key={version.version}>
              <Space>
                <span>v{version.version}</span>
                <Tag color={version.status === 'active' ? 'green' : 'default'}>
                  {version.status}
                </Tag>
                <span>{version.createdBy}</span>
                <span>{version.createdAt}</span>
                <Button type="link" onClick={() => showVersionDetail(version.version)}>
                  查看差异
                </Button>
                {version.status === 'draft' && (
                  <Button
                    type="link"
                    onClick={async () => {
                      await publishAgentVersion(editAgent!.id!, version.version);
                      setDraftAgentVersion(undefined);
                      await onRefreshAgent(editAgent!.id!);
                      await refreshAgentVersions();
                    }}
                  >
                    发布
                  </Button>
                )}
                {version.status === 'archived' && (
                  <Button
                    type="link"
                    onClick={async () => {
                      await rollbackAgentVersion(editAgent!.id!, version.version);
                      await onRefreshAgent(editAgent!.id!);
                      await refreshAgentVersions();
                    }}
                  >
                    回滚
                  </Button>
                )}
              </Space>
            </div>
          ))}
          {versionDetail && (
            <pre style={{ maxHeight: 420, overflow: 'auto', whiteSpace: 'pre-wrap' }}>
              {JSON.stringify(versionDetail.diff, null, 2)}
            </pre>
          )}
        </Space>
      </Drawer>
      <Drawer
        title="应用场景版本历史"
        width={720}
        open={chatAppVersionHistoryVisible}
        onClose={() => setChatAppVersionHistoryVisible(false)}
      >
        <Space direction="vertical" style={{ width: '100%' }}>
          <div>
            当前生效版本：
            {activeChatAppVersion ? `v${activeChatAppVersion.version}` : '尚无发布版本'}
          </div>
          {chatAppVersions.map((version) => (
            <div key={version.version}>
              <Space>
                <span>v{version.version}</span>
                <Tag color={version.status === 'active' ? 'green' : 'default'}>
                  {version.status}
                </Tag>
                <span>{version.createdBy}</span>
                <span>{version.createdAt}</span>
                {version.status === 'draft' && (
                  <>
                    <Button
                      type="link"
                      disabled={Boolean(chatAppAction)}
                      onClick={() => editChatAppDraft(version)}
                    >
                      编辑草稿
                    </Button>
                    <Button
                      type="link"
                      loading={chatAppAction === 'publish'}
                      disabled={Boolean(chatAppAction)}
                      onClick={() => publishChatAppVersionByNumber(version.version)}
                    >
                      发布
                    </Button>
                  </>
                )}
                {version.status === 'archived' && (
                  <Button
                    type="link"
                    loading={chatAppAction === 'rollback'}
                    disabled={Boolean(chatAppAction)}
                    onClick={() => rollbackChatAppVersionByNumber(version.version)}
                  >
                    回滚
                  </Button>
                )}
              </Space>
            </div>
          ))}
        </Space>
      </Drawer>
    </Form>
  );
};

export default AgentForm;

import {
  BizStatusEnum,
  ChatContextType,
  ClarificationInfoType,
  ClarificationOptionType,
  DateInfoType,
  EntityInfoType,
  FilterItemType,
  MsgDataType,
  ParseStateEnum,
  ParseTimeCostType,
  RangeValue,
  SimilarQuestionType,
  SubQuestionGroupType,
} from '../../common/type';
import { createContext, useEffect, useRef, useState } from 'react';
import {
  chatExecute,
  chatParse,
  queryData,
  deleteQuery,
  switchEntity,
  getExecuteSummary,
  executeDecomposed,
} from '../../service';
import { PARSE_ERROR_TIP, PREFIX_CLS, SEARCH_EXCEPTION_TIP } from '../../common/constants';
import { Alert, message, Spin } from 'antd';
import IconFont from '../IconFont';
import CopilotAvatar from '../../Chat/components/CopilotAvatar';
import ExpandParseTip from './ExpandParseTip';
import ParseTip from './ParseTip';
import ExecuteItem from './ExecuteItem';
import { isMobile } from '../../utils/utils';
import classNames from 'classnames';
import Tools from '../Tools';
import SqlItem from './SqlItem';
import PipelineDebugPanel from './PipelineDebugPanel';
import SimilarQuestionItem from './SimilarQuestionItem';
import { AgentType } from '../../Chat/type';
import dayjs, { Dayjs } from 'dayjs';
import { exportCsvFile } from '../../utils/utils';
import { useMethodRegister } from '../../hooks';
import DecompositionResults from './DecompositionResults';

type Props = {
  msg: string;
  conversationId?: number;
  questionId?: number;
  modelId?: number;
  agentId?: number;
  score?: number;
  filter?: any[];
  parseInfos?: ChatContextType[];
  parseTimeCostValue?: ParseTimeCostType;
  msgData?: MsgDataType;
  triggerResize?: boolean;
  isDeveloper?: boolean;
  integrateSystem?: string;
  executeItemNode?: React.ReactNode;
  renderCustomExecuteNode?: boolean;
  isSimpleMode?: boolean;
  isDebugMode?: boolean;
  currentAgent?: AgentType;
  isLastMessage?: boolean;
  onMsgDataLoaded?: (data: MsgDataType, valid: boolean, isRefresh?: boolean) => void;
  onUpdateMessageScroll?: () => void;
  onSendMsg?: (msg: string) => void;
};

export const ChartItemContext = createContext({
  register: (...args: any[]) => {},
  call: (...args: any[]) => {},
});

const ChatItem: React.FC<Props> = ({
  msg,
  conversationId,
  questionId,
  modelId,
  agentId,
  score,
  filter,
  triggerResize,
  parseInfos,
  parseTimeCostValue,
  msgData,
  isDeveloper,
  integrateSystem,
  executeItemNode,
  renderCustomExecuteNode,
  isSimpleMode,
  currentAgent,
  isDebugMode,
  isLastMessage,
  onMsgDataLoaded,
  onUpdateMessageScroll,
  onSendMsg,
}) => {
  const [parseLoading, setParseLoading] = useState(false);
  const [parseTimeCost, setParseTimeCost] = useState<ParseTimeCostType>();
  const [parseInfo, setParseInfo] = useState<ChatContextType>();
  const [parseInfoOptions, setParseInfoOptions] = useState<ChatContextType[]>([]);
  const [preParseInfoOptions, setPreParseInfoOptions] = useState<ChatContextType[]>([]);
  const [parseTip, setParseTip] = useState('');
  const [executeMode, setExecuteMode] = useState(false);
  const [preParseMode, setPreParseMode] = useState(false);
  const [showExpandParseTip, setShowExpandParseTip] = useState(false);
  const [executeLoading, setExecuteLoading] = useState(false);
  const [executeTip, setExecuteTip] = useState('');
  const [executeErrorMsg, setExecuteErrorMsg] = useState('');
  const [data, setData] = useState<MsgDataType>();
  const [entitySwitchLoading, setEntitySwitchLoading] = useState(false);
  const [dimensionFilters, setDimensionFilters] = useState<FilterItemType[]>([]);
  const [dateInfo, setDateInfo] = useState<DateInfoType>({} as DateInfoType);
  const [entityInfo, setEntityInfo] = useState<EntityInfoType>({} as EntityInfoType);
  const [dataCache, setDataCache] = useState<Record<number, { tip: string; data?: MsgDataType }>>(
    {}
  );
  const [isParserError, setIsParseError] = useState<boolean>(false);
  const [decompositionGroups, setDecompositionGroups] = useState<SubQuestionGroupType[]>([]);
  const [decompositionError, setDecompositionError] = useState('');
  const [decompositionWarning, setDecompositionWarning] = useState('');
  const [bizStatus, setBizStatus] = useState<BizStatusEnum>(BizStatusEnum.NONE);
  const summaryPollTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clearSummaryPollTimer = () => {
    if (summaryPollTimerRef.current) {
      clearTimeout(summaryPollTimerRef.current);
      summaryPollTimerRef.current = null;
    }
  };

  useEffect(() => {
    return () => {
      clearSummaryPollTimer();
    };
  }, []);
  const [agentIntro, setAgentIntro] = useState('');
  const [dataScopeIntro, setDataScopeIntro] = useState('');
  const [clarification, setClarification] = useState<ClarificationInfoType | undefined>(undefined);
  const [selectedClarificationOption, setSelectedClarificationOption] = useState('');
  const resetState = () => {
    setParseLoading(false);
    setParseTimeCost(undefined);
    setParseInfo(undefined);
    setParseInfoOptions([]);
    setPreParseMode(false);
    setShowExpandParseTip(false);
    setPreParseInfoOptions([]);
    setParseTip('');
    setExecuteMode(false);
    setDimensionFilters([]);
    setData(undefined);
    setExecuteErrorMsg('');
    setDateInfo({} as DateInfoType);
    setEntityInfo({} as EntityInfoType);
    setDataCache({});
    setIsParseError(false);
    setDecompositionGroups([]);
    setDecompositionError('');
    setDecompositionWarning('');
    setBizStatus(BizStatusEnum.NONE);
    setAgentIntro('');
    setDataScopeIntro('');
    setClarification(undefined);
    setSelectedClarificationOption('');
  };

  const prefixCls = `${PREFIX_CLS}-item`;

  const updateData = (res: Result<MsgDataType>) => {
    let tip: string = '';
    let data: MsgDataType | undefined = undefined;
    const { queryColumns, queryResults, queryState, queryMode, response, chatContext, errorMsg } =
      res.data || {};
    setExecuteErrorMsg(errorMsg);
    if (res.code === 400 || res.code === 401 || res.code === 412) {
      tip = res.msg;
    } else if (res.code !== 200) {
      tip = SEARCH_EXCEPTION_TIP;
    } else if (queryState !== 'SUCCESS') {
      tip = response && typeof response === 'string' ? response : SEARCH_EXCEPTION_TIP;
    } else if (
      (queryColumns && queryColumns.length > 0 && queryResults) ||
      queryMode === 'WEB_PAGE' ||
      queryMode === 'WEB_SERVICE' ||
      queryMode === 'PLAIN_TEXT'
    ) {
      data = res.data;
      tip = '';
    }
    if (chatContext) {
      setDataCache({ ...dataCache, [chatContext!.id!]: { tip, data } });
    }
    if (data) {
      setData(data);
      setExecuteTip('');
      return true;
    }
    setExecuteTip(tip || SEARCH_EXCEPTION_TIP);
    return false;
  };

  const onExecute = async (
    parseInfoValue: ChatContextType,
    parseInfos?: ChatContextType[],
    isSwitchParseInfo?: boolean,
    isRefresh = false
  ) => {
    setExecuteMode(true);
    if (isSwitchParseInfo) {
      setEntitySwitchLoading(true);
    } else {
      setExecuteLoading(true);
    }
    try {
      const res: any = await chatExecute(msg, conversationId!, parseInfoValue, agentId, true);
      const valid = updateData(res);
      onMsgDataLoaded?.(
        {
          ...res.data,
          parseInfos,
          queryId: parseInfoValue.queryId,
        },
        valid,
        isRefresh
      );
      const queryId = parseInfoValue.queryId; // 伪流式 大模型输出
      clearSummaryPollTimer();
      if (queryId != undefined && res.data.queryState != 'INVALID' && res.data.interpretStreaming) {
        const MAX_POLL_ATTEMPTS = 120;
        const getSummary = async (baseData: any, targetQueryId: number, attempt: number) => {
          if (attempt >= MAX_POLL_ATTEMPTS) {
            clearSummaryPollTimer();
            return;
          }
          try {
            const res2: any = await getExecuteSummary(targetQueryId);
            const summaryPayload = res2?.data;
            if (!summaryPayload) {
              clearSummaryPollTimer();
              return;
            }
            const merged =
              summaryPayload.queryMode == null
                ? {
                    ...baseData,
                    textSummary: summaryPayload.textSummary,
                    interpretStatus: summaryPayload.interpretStatus ?? baseData.interpretStatus,
                    interpretRelevance:
                      summaryPayload.interpretRelevance ?? baseData.interpretRelevance,
                    interpretWarning: summaryPayload.interpretWarning ?? baseData.interpretWarning,
                    interpretStreaming: summaryPayload.interpretStreaming,
                  }
                : summaryPayload;
            setData(merged);
            const stillStreaming =
              summaryPayload.interpretStreaming === true ||
              (summaryPayload.interpretStreaming === undefined && summaryPayload.queryMode == null);
            if (stillStreaming) {
              summaryPollTimerRef.current = setTimeout(
                () => getSummary(baseData, targetQueryId, attempt + 1),
                500
              );
            } else {
              clearSummaryPollTimer();
            }
          } catch {
            clearSummaryPollTimer();
          }
        };
        summaryPollTimerRef.current = setTimeout(() => getSummary(res.data, queryId, 0), 500);
      }
    } catch (e) {
      const tip = SEARCH_EXCEPTION_TIP;
      setExecuteTip(SEARCH_EXCEPTION_TIP);
      setDataCache({ ...dataCache, [parseInfoValue!.id!]: { tip } });
    }
    if (isSwitchParseInfo) {
      setEntitySwitchLoading(false);
    } else {
      setExecuteLoading(false);
    }
  };

  const updateDimensionFitlers = (filters: FilterItemType[]) => {
    setDimensionFilters(
      filters.sort((a, b) => {
        if (a.name < b.name) {
          return -1;
        }
        if (a.name > b.name) {
          return 1;
        }
        return 0;
      })
    );
  };

  const sendMsg = async () => {
    setParseLoading(true);
    const parseData: any = await chatParse({
      queryText: msg,
      chatId: conversationId,
      modelId,
      agentId,
      filters: filter,
    });
    setParseLoading(false);
    const { code, data } = parseData || {};
    const {
      state,
      selectedParses,
      candidateParses,
      queryId,
      parseTimeCost,
      errorMsg,
      subQuestionGroups,
      decompositionWarning: parseWarning,
      bizStatus: parseBizStatus,
      agentIntro: parseAgentIntro,
      dataScopeIntro: parseDataScopeIntro,
      clarification: parseClarification,
    } = data || {};
    setDecompositionWarning(parseWarning || '');
    setBizStatus(parseBizStatus || BizStatusEnum.NONE);
    setAgentIntro(parseAgentIntro || '');
    setDataScopeIntro(parseDataScopeIntro || '');
    setClarification(parseClarification);
    setSelectedClarificationOption('');
    if (code === 200 && subQuestionGroups?.length) {
      setDecompositionGroups(subQuestionGroups);
      setDecompositionError('');
      setParseTimeCost(parseTimeCost);
      setParseInfoOptions([]);
      setPreParseInfoOptions([]);
      const firstCandidate = subQuestionGroups.find(
        group => group.candidateParses?.length
      )?.candidateParses?.[0];
      setParseInfo(firstCandidate ? { ...firstCandidate, queryId } : undefined);
      setExecuteMode(true);
      setExecuteLoading(true);
      setExecuteTip('');
      if (queryId == null) {
        setExecuteLoading(false);
        setDecompositionError('缺少拆解查询标识，无法执行子问题。');
        return;
      }
      try {
        const executeResp = await executeDecomposed({
          queryText: msg,
          chatId: conversationId,
          agentId,
          queryId,
          filters: filter,
        });
        if (executeResp.code === 200 && executeResp.data) {
          setData(executeResp.data);
          setExecuteErrorMsg(executeResp.data.errorMsg || '');
          onMsgDataLoaded?.(
            {
              ...executeResp.data,
              parseInfos: subQuestionGroups
                .flatMap(group => group.candidateParses || [])
                .map(parseInfo => ({ ...parseInfo, queryId })),
              queryId,
            },
            executeResp.data.queryState === 'SUCCESS'
          );
        } else {
          setDecompositionError(executeResp.msg || SEARCH_EXCEPTION_TIP);
        }
      } catch (e) {
        setDecompositionError(SEARCH_EXCEPTION_TIP);
      } finally {
        setExecuteLoading(false);
      }
      return;
    }

    setDecompositionGroups([]);
    setDecompositionError('');
    const parses = selectedParses?.concat(candidateParses || []) || [];
    const isActiveClarification =
      parseBizStatus === BizStatusEnum.NEED_CLARIFICATION && Boolean(parseClarification?.question);
    if (
      code === 200 &&
      (parseBizStatus === BizStatusEnum.NON_DATA_QUERY ||
        parseBizStatus === BizStatusEnum.OUT_OF_SCOPE ||
        isActiveClarification)
    ) {
      setExecuteMode(false);
      setParseInfo({ queryId } as any);
      onMsgDataLoaded?.(
        {
          queryId,
          queryText: msg,
          queryState: 'INVALID',
          bizStatus: parseBizStatus,
          agentIntro: parseAgentIntro,
          dataScopeIntro: parseDataScopeIntro,
          clarification: parseClarification,
          decompositionWarning: parseWarning,
        } as MsgDataType,
        false
      );
      return;
    }
    if (
      code !== 200 ||
      state === ParseStateEnum.FAILED ||
      !parses.length ||
      (!parses[0]?.properties?.type && !parses[0]?.queryMode)
    ) {
      setParseTip(state === ParseStateEnum.FAILED && errorMsg ? errorMsg : PARSE_ERROR_TIP);

      setParseInfo({ queryId } as any);
      return;
    }
    onUpdateMessageScroll?.();
    const parseInfos = parses.slice(0, 5).map((item: any) => ({
      ...item,
      queryId,
    }));
    const needsFeedbackConfirm = currentAgent?.enableFeedback === 1 && parseInfos.length > 1;
    if (needsFeedbackConfirm) {
      setPreParseInfoOptions(parseInfos);
      setShowExpandParseTip(true);
      setPreParseMode(true);
    }
    setParseInfoOptions(parseInfos || []);
    const parseInfoValue = parseInfos[0];
    if (!needsFeedbackConfirm) {
      setParseInfo(parseInfoValue);
    }
    setParseTimeCost(parseTimeCost);
    setEntityInfo(parseInfoValue.entityInfo || {});
    updateDimensionFitlers(parseInfoValue?.dimensionFilters || []);
    setDateInfo(parseInfoValue?.dateInfo);
    if (!needsFeedbackConfirm) {
      onExecute(parseInfoValue, parseInfos);
    }
  };

  const initChatItem = (msg, msgData) => {
    if (msgData) {
      setDecompositionWarning(msgData.decompositionWarning || '');
      setBizStatus(msgData.bizStatus || BizStatusEnum.NONE);
      setAgentIntro(msgData.agentIntro || '');
      setDataScopeIntro(msgData.dataScopeIntro || '');
      setClarification(msgData.clarification);
      setSelectedClarificationOption('');
      const isDecomposed = Boolean(
        msgData.decompositionStatus || msgData.relatedResults?.length,
      );
      const isActiveClarification =
        msgData.bizStatus === BizStatusEnum.NEED_CLARIFICATION &&
        Boolean(msgData.clarification?.question);
      const isRejected =
        msgData.bizStatus === BizStatusEnum.NON_DATA_QUERY ||
        msgData.bizStatus === BizStatusEnum.OUT_OF_SCOPE ||
        isActiveClarification;
      const parseInfoOptionsValue = isDecomposed
        ? []
        : parseInfos && parseInfos.length > 0
        ? parseInfos.map(item => ({ ...item, queryId: msgData.queryId }))
        : isRejected
        ? ([] as any[])
        : [{ ...msgData.chatContext, queryId: msgData.queryId }];
      const parseInfoValue = parseInfoOptionsValue[0];
      setParseInfoOptions(parseInfoOptionsValue);
      setParseInfo(parseInfoValue);
      setParseTimeCost(parseTimeCostValue);
      updateDimensionFitlers(parseInfoValue?.dimensionFilters || []);
      setDateInfo(parseInfoValue?.dateInfo);
      setExecuteMode(isRejected ? false : true);
      if (isRejected) {
        return;
      }
      if (isDecomposed) {
        setData(msgData);
        setExecuteTip('');
        setExecuteErrorMsg(msgData.errorMsg || '');
      } else {
        updateData({ code: 200, data: msgData, msg: 'success' });
      }
    } else if (msg) {
      sendMsg();
    }
  };

  useEffect(() => {
    if (data !== undefined || executeTip !== '' || parseLoading) {
      return;
    }
    initChatItem(msg, msgData);
  }, [msg, msgData]);

  const onSwitchEntity = async (entityId: string) => {
    setEntitySwitchLoading(true);
    const res = await switchEntity(entityId, data?.chatContext?.modelId, conversationId || 0);
    setEntitySwitchLoading(false);
    setData(res.data);
    const { chatContext, entityInfo } = res.data || {};
    const chatContextValue = { ...(chatContext || {}), queryId: parseInfo?.queryId };
    setParseInfo(chatContextValue);
    setEntityInfo(entityInfo);
    updateDimensionFitlers(chatContextValue?.dimensionFilters || []);
    setDateInfo(chatContextValue?.dateInfo);
    setDataCache({ ...dataCache, [chatContextValue.id!]: { tip: '', data: res.data } });
  };

  const onFiltersChange = (dimensionFilters: FilterItemType[]) => {
    setDimensionFilters(dimensionFilters);
  };

  const onDateInfoChange = (dates: [Dayjs | null, Dayjs | null] | null) => {
    if (dates && dates[0] && dates[1]) {
      const [start, end] = dates;
      setDateInfo({
        ...(dateInfo || {}),
        startDate: dayjs(start).format('YYYY-MM-DD'),
        endDate: dayjs(end).format('YYYY-MM-DD'),
        dateMode: 'BETWEEN',
        unit: 0,
      });
    }
  };

  const handlePresetClick = (range: RangeValue) => {
    setDateInfo({
      ...(dateInfo || {}),
      startDate: dayjs(range[0]).format('YYYY-MM-DD'),
      endDate: dayjs(range[1]).format('YYYY-MM-DD'),
      dateMode: 'BETWEEN',
      unit: 0,
    });
  };

  const onRefresh = async (parseInfoValue?: ChatContextType) => {
    setEntitySwitchLoading(true);
    const { dimensions, metrics, id, queryId } = parseInfoValue || parseInfo || {};
    const chatContextValue = {
      dimensions,
      metrics,
      dateInfo,
      dimensionFilters,
      parseId: id,
      queryId,
    };
    const res: any = await queryData(chatContextValue);
    setEntitySwitchLoading(false);
    if (res.code === 200) {
      const resChatContext = res.data?.chatContext;
      const contextValue = { ...(resChatContext || chatContextValue), queryId };
      const dataValue = {
        ...res.data,
        chatContext: contextValue,
        parseInfos: parseInfoOptions,
        queryId,
      };
      onMsgDataLoaded?.(dataValue, true, true);
      setData(dataValue);
      setParseInfo(contextValue);
      setDataCache({ ...dataCache, [id!]: { tip: '', data: dataValue } });
    }
  };

  const deleteQueryInfo = async (queryId: number) => {
    const { code }: any = await deleteQuery(queryId);
    if (code === 200) {
      resetState();
      initChatItem(msg, undefined);
    }
  };

  const onSelectParseInfo = async (parseInfoValue: ChatContextType) => {
    setParseInfo(parseInfoValue);
    updateDimensionFitlers(parseInfoValue.dimensionFilters || []);
    setDateInfo(parseInfoValue.dateInfo);
    if (parseInfoValue.entityInfo) {
      setEntityInfo(parseInfoValue.entityInfo);
    }
    if (dataCache[parseInfoValue.id!]) {
      const { tip, data } = dataCache[parseInfoValue.id!];
      setExecuteTip(tip);
      setData(data);
      onMsgDataLoaded?.(
        {
          ...(data as any),
          parseInfos,
          queryId: parseInfoValue.queryId,
        },
        true,
        true
      );
    } else {
      onExecute(parseInfoValue, parseInfoOptions, true);
    }
  };

  const onExpandSelectParseInfo = async (parseInfoValue: ChatContextType) => {
    setParseInfo(parseInfoValue);
    setPreParseMode(false);
    const { id: parseId, queryId } = parseInfoValue;
    setParseLoading(true);
    const { code, data }: any = await chatParse({
      queryText: msg,
      chatId: conversationId,
      modelId,
      agentId,
      filters: filter,
      parseId,
      queryId,
      parseInfo: parseInfoValue,
    });
    setParseLoading(false);
    if (code === 200) {
      setParseTimeCost(data.parseTimeCost);
      const parseInfo = data.selectedParses[0];
      parseInfo.queryId = data.queryId;
      setParseInfoOptions([parseInfo]);
      setParseInfo(parseInfo);
      updateDimensionFitlers(parseInfo.dimensionFilters || []);
      setDateInfo(parseInfo.dateInfo);
      if (parseInfo.entityInfo) {
        setEntityInfo(parseInfo.entityInfo);
      }
      onExecute(parseInfo, [parseInfo], true, true);
    }
  };

  const onExportData = () => {
    if (
      decompositionGroups.length > 0 ||
      data?.decompositionStatus ||
      data?.relatedResults?.length
    ) {
      message.info('多数据集查询结果暂不支持合并导出');
      return;
    }
    const { queryColumns, queryResults } = data || {};
    if (!!queryResults && !!queryColumns) {
      const exportData = queryResults.map(item => {
        return queryColumns.reduce((result, column) => {
          result[column.name || column.nameEn] = item[column.nameEn];
          return result;
        }, {});
      });
      if (exportData.length === 0) {
        message.error('该条消息暂不支持该操作');
        return;
      }
      exportCsvFile(exportData);
    }
  };

  const onSelectQuestion = (question: SimilarQuestionType) => {
    onSendMsg?.(question.queryText);
  };

  const onSelectClarificationOption = (option: ClarificationOptionType) => {
    const nextQuery = (option.value || option.label || '').trim();
    if (!nextQuery || selectedClarificationOption) {
      return;
    }
    setSelectedClarificationOption(nextQuery);
    onSendMsg?.(nextQuery);
  };

  const contentClass = classNames(`${prefixCls}-content`, {
    [`${prefixCls}-content-mobile`]: isMobile,
  });
  const isDecompositionResult =
    decompositionGroups.length > 0 ||
    Boolean(data?.decompositionStatus) ||
    Boolean(data?.relatedResults?.length);

  const { llmReq, llmResp } = parseInfo?.properties?.CONTEXT || {};

  const { register, call } = useMethodRegister(() => message.error('该条消息暂不支持该操作'));

  const actualQueryText =
    llmReq?.queryText || parseInfo?.properties?.CONTEXT?.queryText || msg;
  const effectiveQueryId = parseInfo?.queryId || data?.queryId || questionId;
  return (
    <ChartItemContext.Provider value={{ register, call }}>
      <div className={prefixCls}>
        {!isMobile && <CopilotAvatar className={`${prefixCls}-avatar`} />}
        <div className={isMobile ? `${prefixCls}-mobile-msg-card` : `${prefixCls}-body`}>
          <div className={`${prefixCls}-time`}>
            {parseTimeCost?.parseStartTime
              ? dayjs(parseTimeCost.parseStartTime).format('M月D日 HH:mm')
              : ''}
          </div>
          <div className={contentClass}>
            <>
              {currentAgent?.enableFeedback === 1 && !questionId && showExpandParseTip && (
                <div style={{ marginBottom: 10 }}>
                  <ExpandParseTip
                    isSimpleMode={isSimpleMode}
                    parseInfoOptions={preParseInfoOptions}
                    agentId={agentId}
                    integrateSystem={integrateSystem}
                    parseTimeCost={parseTimeCost?.parseTime}
                    isDeveloper={isDeveloper}
                    isDebugMode={isDebugMode}
                    onSelectParseInfo={onExpandSelectParseInfo}
                    onSwitchEntity={onSwitchEntity}
                    onFiltersChange={onFiltersChange}
                    onDateInfoChange={onDateInfoChange}
                    onRefresh={onRefresh}
                    handlePresetClick={handlePresetClick}
                  />
                </div>
              )}

              {!preParseMode && (
                <ParseTip
                  isSimpleMode={isSimpleMode}
                  parseLoading={parseLoading}
                  parseInfoOptions={parseInfoOptions}
                  parseTip={parseTip}
                  currentParseInfo={parseInfo}
                  agentId={agentId}
                  dimensionFilters={dimensionFilters}
                  dateInfo={dateInfo}
                  entityInfo={entityInfo}
                  integrateSystem={integrateSystem}
                  parseTimeCost={parseTimeCost?.parseTime}
                  isDeveloper={isDeveloper}
                  isDebugMode={isDebugMode}
                  onSelectParseInfo={onSelectParseInfo}
                  onSwitchEntity={onSwitchEntity}
                  onFiltersChange={onFiltersChange}
                  onDateInfoChange={onDateInfoChange}
                  onRefresh={() => {
                    onRefresh();
                  }}
                  handlePresetClick={handlePresetClick}
                />
              )}
            </>

            {(bizStatus === BizStatusEnum.NON_DATA_QUERY ||
              bizStatus === BizStatusEnum.OUT_OF_SCOPE) && (
              <Alert
                type="info"
                showIcon
                className={`${prefixCls}-intent-tip`}
                message={
                  bizStatus === BizStatusEnum.NON_DATA_QUERY
                    ? '我的能力范围'
                    : '超出数据范围'
                }
                description={
                  <div>
                    {agentIntro && <div>{agentIntro}</div>}
                    {bizStatus === BizStatusEnum.OUT_OF_SCOPE && dataScopeIntro && (
                      <div style={{ marginTop: 4 }}>{dataScopeIntro}</div>
                    )}
                  </div>
                }
              />
            )}

            {bizStatus === BizStatusEnum.NEED_CLARIFICATION && clarification?.question && (
              <div className={`${prefixCls}-clarification-card`}>
                <div className={`${prefixCls}-clarification-title`}>请进一步明确查询口径</div>
                <div className={`${prefixCls}-clarification-question`}>
                  {clarification.question}
                </div>
                {Boolean(clarification.options?.length) && (
                  <div className={`${prefixCls}-clarification-options`}>
                    {clarification.options.map((option, index) => {
                      const optionValue = (option.value || option.label || '').trim();
                      const isSelected =
                        Boolean(selectedClarificationOption) &&
                        selectedClarificationOption === optionValue;
                      return (
                        <button
                          type="button"
                          key={`${option.label}-${index}`}
                          className={classNames(`${prefixCls}-clarification-option`, {
                            [`${prefixCls}-clarification-option-selected`]: isSelected,
                            [`${prefixCls}-clarification-option-disabled`]:
                              Boolean(selectedClarificationOption) && !isSelected,
                          })}
                          disabled={Boolean(selectedClarificationOption)}
                          onClick={() => onSelectClarificationOption(option)}
                        >
                          <span className={`${prefixCls}-clarification-option-label`}>
                            {option.label}
                          </span>
                          {option.description && (
                            <span className={`${prefixCls}-clarification-option-desc`}>
                              {option.description}
                            </span>
                          )}
                        </button>
                      );
                    })}
                  </div>
                )}
                <div className={`${prefixCls}-clarification-hint`}>
                  点击上方选项继续查询，或在输入框中直接补充说明。
                </div>
              </div>
            )}

            {decompositionWarning && (
              <Alert type="warning" showIcon message={decompositionWarning} />
            )}
            {executeMode && (
              <Spin spinning={entitySwitchLoading}>
                <div style={{ minHeight: 50 }}>
                  {!isMobile &&
                    !isDecompositionResult &&
                    parseInfo?.sqlInfo &&
                    isDeveloper &&
                    isDebugMode &&
                    !isSimpleMode && (
                      <SqlItem
                        agentId={agentId}
                        queryId={parseInfo.queryId}
                        question={actualQueryText}
                        llmReq={llmReq}
                        llmResp={llmResp}
                        integrateSystem={integrateSystem}
                        queryMode={parseInfo.queryMode}
                        sqlInfo={parseInfo.sqlInfo}
                        sqlTimeCost={parseTimeCost?.sqlTime}
                        executeErrorMsg={executeErrorMsg}
                      />
                    )}
                  {isDecompositionResult ? (
                    <DecompositionResults
                      groups={decompositionGroups}
                      data={data}
                      loading={executeLoading}
                      executionError={decompositionError}
                      isSimpleMode={isSimpleMode}
                      triggerResize={triggerResize}
                    />
                  ) : (
                    <ExecuteItem
                      isSimpleMode={isSimpleMode}
                      queryId={parseInfo?.queryId}
                      question={actualQueryText}
                      queryMode={parseInfo?.queryMode}
                      executeLoading={executeLoading}
                      executeTip={executeTip}
                      executeErrorMsg={executeErrorMsg}
                      chartIndex={0}
                      data={data}
                      triggerResize={triggerResize}
                      executeItemNode={executeItemNode}
                      isDeveloper={isDeveloper}
                      isDebugMode={isDebugMode}
                      renderCustomExecuteNode={renderCustomExecuteNode}
                    />
                  )}
                </div>
              </Spin>
            )}
            {executeMode &&
              !executeLoading &&
              !isSimpleMode &&
              parseInfo?.queryMode !== 'PLAIN_TEXT' && (
                <SimilarQuestionItem
                  queryId={parseInfo?.queryId}
                  defaultExpanded={parseTip !== '' || executeTip !== ''}
                  similarQueries={data?.similarQueries}
                  onSelectQuestion={onSelectQuestion}
                />
              )}
            {isDeveloper && isDebugMode && !isSimpleMode && Boolean(effectiveQueryId) && (
              <PipelineDebugPanel
                queryId={effectiveQueryId}
                agentId={agentId}
                question={actualQueryText}
                parseTimeMs={parseTimeCost?.parseTime}
                queryTimeMs={data?.queryTimeCost}
              />
            )}
          </div>
          {(parseTip !== '' || (executeMode && !executeLoading)) &&
            parseInfo?.queryMode !== 'PLAIN_TEXT' && (
              <Tools
                isLastMessage={isLastMessage}
                queryId={parseInfo?.queryId || 0}
                scoreValue={score}
                isParserError={isParserError}
                onExportData={() => {
                  onExportData();
                }}
                isSimpleMode={isSimpleMode}
                onReExecute={queryId => {
                  deleteQueryInfo(queryId);
                }}
              />
            )}
        </div>
      </div>
    </ChartItemContext.Provider>
  );
};

export default ChatItem;

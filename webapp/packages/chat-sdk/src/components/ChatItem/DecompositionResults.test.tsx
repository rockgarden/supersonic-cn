import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import React from 'react';
import { BizStatusEnum, MsgDataType, SubQuestionGroupType } from '../../common/type';
import * as service from '../../service';
import DecompositionResults from './DecompositionResults';
import ChatItem from './index';

jest.mock('./ExecuteItem', () => () => null);
jest.mock('./ParseTip', () => () => null);
jest.mock('./ExpandParseTip', () => () => null);
jest.mock('./SqlItem', () => () => null);
jest.mock('./SimilarQuestionItem', () => () => null);
jest.mock('../Tools', () => () => null);

describe('DecompositionResults', () => {
  it('shows each failed subquestion and explains that results are not merged', () => {
    const groups: SubQuestionGroupType[] = [
      {
        subQuestionId: 1,
        rewrittenQuestion: '查询订单总额',
        dataSetId: 12,
        status: 'FAILED',
        errorMsg: '没有可执行的解析候选',
        candidateParses: [],
      },
    ];

    render(<DecompositionResults groups={groups} />);

    expect(screen.getByText('查询订单总额')).toBeInTheDocument();
    expect(screen.getByText('没有可执行的解析候选')).toBeInTheDocument();
    expect(screen.getByText(/不进行跨数据集汇总或对比/)).toBeInTheDocument();
  });

  it('reconstructs subquestions when rendering a historical result', () => {
    const data = {
      decompositionStatus: 'PARTIAL',
      relatedResults: [
        {
          subQuestionId: 1,
          subQuestionText: '查询订单总额',
          subQuestionDataSetId: 12,
          queryState: 'FAILED',
          errorMsg: '查询执行失败',
        },
      ],
    } as MsgDataType;

    render(<DecompositionResults data={data} />);

    expect(screen.getByText('查询订单总额')).toBeInTheDocument();
    expect(screen.getByText('查询执行失败')).toBeInTheDocument();
    expect(screen.getByText('多数据集查询部分完成')).toBeInTheDocument();
  });

  it('renders every failed group when restoring a failed chat item', async () => {
    const data = {
      decompositionStatus: 'PARTIAL',
      subQuestionId: 1,
      subQuestionText: '查询订单',
      subQuestionDataSetId: 12,
      queryState: 'INVALID',
      errorMsg: '订单查询失败',
      relatedResults: [{
        subQuestionId: 2,
        subQuestionText: '查询库存',
        subQuestionDataSetId: 13,
        queryState: 'INVALID',
        errorMsg: '库存查询失败',
      }],
    } as MsgDataType;

    render(<ChatItem msg="查询订单和库存" msgData={data} isSimpleMode />);

    expect(await screen.findByText('订单查询失败')).toBeInTheDocument();
    expect(screen.getByText('库存查询失败')).toBeInTheDocument();
  });

  it('shows a coverage warning when restoring a fallback result', async () => {
    const data = {
      queryState: 'SUCCESS',
      queryMode: 'PLAIN_TEXT',
      decompositionWarning: '请确认结果是否覆盖完整问题',
    } as MsgDataType;

    render(<ChatItem msg="查询问题" msgData={data} isSimpleMode />);

    expect(await screen.findByText('请确认结果是否覆盖完整问题')).toBeInTheDocument();
  });

  it('shows the coverage warning even when fallback parsing fails', async () => {
    jest.spyOn(service, 'chatParse').mockResolvedValue({
      code: 200,
      data: {
        state: 'FAILED',
        decompositionWarning: '拆解未完成，请核对问题覆盖范围',
      },
    } as never);

    render(<ChatItem msg="查询问题" isSimpleMode />);

    expect(await screen.findByText('拆解未完成，请核对问题覆盖范围')).toBeInTheDocument();
  });

  it('renders out-of-scope subquestion cleanly alongside succeeded subquestion', () => {
    const groups: SubQuestionGroupType[] = [
      {
        subQuestionId: 1,
        rewrittenQuestion: '查询利润指标的同比增长率数据',
        dataSetId: 2,
        status: 'SUCCEEDED',
        candidateParses: [{ dataSet: { name: '企业数据集' } } as any],
      },
      {
        subQuestionId: 2,
        rewrittenQuestion: '查询用户留存率指标数据',
        dataSetId: null,
        status: 'FAILED',
        errorMsg: '超出数据范围：当前助手的数据集中未找到与「用户留存率」相关的数据，无法查询该部分。',
        candidateParses: [],
      },
    ];
    const data = {
      decompositionStatus: 'PARTIAL',
      subQuestionId: 1,
      subQuestionText: '查询利润指标的同比增长率数据',
      subQuestionDataSetId: 2,
      queryState: 'SUCCESS',
      relatedResults: [
        {
          subQuestionId: 2,
          subQuestionText: '查询用户留存率指标数据',
          queryState: 'INVALID',
          errorMsg: '超出数据范围：当前助手的数据集中未找到与「用户留存率」相关的数据，无法查询该部分。',
        },
      ],
    } as MsgDataType;

    render(<DecompositionResults groups={groups} data={data} />);

    expect(screen.getByText('多数据集查询部分完成')).toBeInTheDocument();
    expect(screen.getByText('查询利润指标的同比增长率数据')).toBeInTheDocument();
    expect(screen.getByText('查询用户留存率指标数据')).toBeInTheDocument();
    expect(screen.getByText('超出数据范围')).toBeInTheDocument();
    expect(screen.getByText('数据集：无匹配数据集')).toBeInTheDocument();
    expect(
      screen.getByText('超出数据范围：当前助手的数据集中未找到与「用户留存率」相关的数据，无法查询该部分。')
    ).toBeInTheDocument();
  });

  it('renders interactive clarification card and sends option value when clicked', async () => {
    const onSendMsg = jest.fn();
    jest.spyOn(service, 'chatParse').mockResolvedValue({
      code: 200,
      data: {
        queryId: 301,
        state: 'COMPLETED',
        bizStatus: BizStatusEnum.NEED_CLARIFICATION,
        clarification: {
          ambiguityType: 'METRIC_CONFLICT',
          question: '您想查询的「销售额」是指销售金额还是销售数量？',
          options: [
            {
              label: '销售金额',
              value: '查询上个月的销售金额',
              description: '订单成交总金额',
            },
            {
              label: '销售数量',
              value: '查询上个月的销售数量',
              description: '售出商品总件数',
            },
          ],
        },
      },
    } as never);

    render(<ChatItem msg="上个月的销售额" isSimpleMode onSendMsg={onSendMsg} />);

    expect(await screen.findByText('请进一步明确查询口径')).toBeInTheDocument();
    expect(screen.getByText('您想查询的「销售额」是指销售金额还是销售数量？')).toBeInTheDocument();
    const amountBtn = screen.getByRole('button', { name: /销售金额/ });
    fireEvent.click(amountBtn);

    expect(onSendMsg).toHaveBeenCalledTimes(1);
    expect(onSendMsg).toHaveBeenCalledWith('查询上个月的销售金额');
    expect(amountBtn).toBeDisabled();
  });

  it('restores persisted clarification card from historical msgData', async () => {
    const data = {
      queryId: 302,
      queryState: 'INVALID',
      bizStatus: BizStatusEnum.NEED_CLARIFICATION,
      clarification: {
        ambiguityType: 'TIME_CALIBER',
        question: '请问「上个月」是按自然月还是财务月统计？',
        options: [
          { label: '自然月', value: '查询上个自然月的销售金额' },
          { label: '财务月', value: '查询上个财务月的销售金额' },
        ],
      },
    } as MsgDataType;

    render(<ChatItem msg="上个月的销售金额" msgData={data} isSimpleMode />);

    expect(await screen.findByText('请问「上个月」是按自然月还是财务月统计？')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /自然月/ })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /财务月/ })).toBeInTheDocument();
  });

  it('executes first parse candidate instead of stalling when enableFeedback is disabled', async () => {
    jest.spyOn(service, 'chatParse').mockResolvedValue({
      code: 200,
      data: {
        queryId: 303,
        state: 'COMPLETED',
        selectedParses: [
          { id: 1, queryMode: 'LLM_S2SQL', properties: {} },
          { id: 2, queryMode: 'LLM_S2SQL', properties: {} },
        ],
      },
    } as never);
    const executeSpy = jest.spyOn(service, 'chatExecute').mockResolvedValue({
      code: 200,
      data: {
        queryId: 303,
        queryState: 'SUCCESS',
        queryMode: 'LLM_S2SQL',
        queryColumns: [{ name: '访问次数', nameEn: 'visits' }],
        queryResults: [{ visits: 42 }],
      },
    } as never);

    render(
      <ChatItem
        msg="查访问次数"
        conversationId={1}
        agentId={1}
        currentAgent={{ id: 1, enableFeedback: 0 } as any}
        isSimpleMode
      />
    );

    await waitFor(() => {
      expect(executeSpy).toHaveBeenCalledTimes(1);
    });
    expect(executeSpy).toHaveBeenCalledWith(
      '查访问次数',
      1,
      expect.objectContaining({ id: 1, queryId: 303 }),
      1,
      true
    );
  });
});

import { fireEvent, render, screen } from '@testing-library/react';
import React from 'react';
import { MsgDataType } from '../../common/type';
import ExecuteItem from './ExecuteItem';

jest.mock('react-markdown', () => ({
  __esModule: true,
  default: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
}));
jest.mock('react-syntax-highlighter', () => ({
  Prism: ({ children }: { children: React.ReactNode }) => <pre>{children}</pre>,
}));
jest.mock('react-syntax-highlighter/dist/esm/styles/prism', () => ({
  solarizedlight: {},
}));
jest.mock('../ChatMsg/MarkDown', () => ({
  __esModule: true,
  default: ({ markdown }: { markdown: string }) => (
    <div data-testid="plain-text-markdown">{markdown}</div>
  ),
}));
jest.mock('../ChatMsg', () => () => <div data-testid="chat-msg" />);
jest.mock('../ChatMsg/WebPage', () => () => <div data-testid="web-page" />);

describe('ExecuteItem', () => {
  it('renders PLAIN_TEXT textResult through MarkDown component', () => {
    const data = {
      queryState: 'SUCCESS',
      queryMode: 'PLAIN_TEXT',
      textResult: '**经营分析助手**\n\n- 销售主题：销售额、订单量',
    } as MsgDataType;

    render(
      <ExecuteItem
        queryId={1}
        question="你能查哪些数据？"
        queryMode="PLAIN_TEXT"
        executeLoading={false}
        chartIndex={0}
        data={data}
      />
    );

    const md = screen.getByTestId('plain-text-markdown');
    expect(md).toBeInTheDocument();
    expect(md.textContent).toContain('**经营分析助手**');
    expect(md.textContent).toContain('- 销售主题：销售额、订单量');
  });

  it('renders WARNING banner alongside ChatMsg', () => {
    const data = {
      queryId: 2,
      queryState: 'SUCCESS',
      queryMode: 'LLM_S2SQL',
      textSummary: '前 30 条记录中 A100 领先。',
      interpretStatus: 'WARNING',
      interpretWarning: '结果命中 LIMIT 截断，仅展示前 30 条。',
    } as MsgDataType;

    render(
      <ExecuteItem
        queryId={2}
        question="各品牌利润"
        queryMode="LLM_S2SQL"
        executeLoading={false}
        chartIndex={0}
        data={data}
      />
    );

    expect(screen.getByText('结果命中 LIMIT 截断，仅展示前 30 条。')).toBeInTheDocument();
    expect(screen.getByText('前 30 条记录中 A100 领先。')).toBeInTheDocument();
    expect(screen.getByTestId('chat-msg')).toBeInTheDocument();
  });

  it('collapses ChatMsg by default on MISMATCH and expands on click', () => {
    const data = {
      queryId: 3,
      queryState: 'SUCCESS',
      queryMode: 'LLM_S2SQL',
      textSummary: '当前查出的是访问次数，与提问的销售额不符。',
      interpretStatus: 'MISMATCH',
      interpretWarning: '指标与提问不符：提问查销售额，实际查访问次数。',
    } as MsgDataType;

    render(
      <ExecuteItem
        queryId={3}
        question="各部门销售额"
        queryMode="LLM_S2SQL"
        executeLoading={false}
        chartIndex={0}
        data={data}
      />
    );

    expect(
      screen.getByText('指标与提问不符：提问查销售额，实际查访问次数。')
    ).toBeInTheDocument();
    expect(screen.queryByTestId('chat-msg')).toBeNull();

    fireEvent.click(screen.getByText('展开查看原始查询结果'));
    expect(screen.getByTestId('chat-msg')).toBeInTheDocument();
    expect(screen.getByText('收起原始查询结果')).toBeInTheDocument();
  });
});

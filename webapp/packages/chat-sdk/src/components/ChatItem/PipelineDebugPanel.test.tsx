import React from 'react';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import * as service from '../../service';
import PipelineDebugPanel from './PipelineDebugPanel';

describe('PipelineDebugPanel', () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it('lazy loads debug trace in right drawer and filters LLM/skipped nodes', async () => {
    const spy = jest.spyOn(service, 'getDebugTrace').mockResolvedValue({
      code: 200,
      msg: 'success',
      data: {
        queryId: 42,
        agentId: 3,
        queryText: '上月销售额',
        totalCostMs: 320,
        status: 'SUCCESS',
        phases: [
          {
            id: 'phase-parse',
            stage: 'PARSE',
            name: '问答解析',
            kind: 'PHASE',
            status: 'SUCCESS',
            startTime: 1000,
            costMs: 320,
            children: [
              {
                id: 'n1',
                stage: 'PARSING',
                name: 'NL2PluginParser',
                kind: 'SPI',
                status: 'SKIPPED',
                startTime: 1000,
                costMs: 0,
              },
              {
                id: 'n2',
                stage: 'PARSING',
                name: 'OnePassSCSqlGenStrategy',
                kind: 'LLM',
                status: 'SUCCESS',
                startTime: 1010,
                costMs: 280,
                summary: 'id=S2SQL_PARSER',
                artifacts: [
                  {
                    title: 'Prompt & 响应',
                    type: 'llm_io',
                    data: {
                      promptMeta: 'id=S2SQL_PARSER, profile=zh-cn',
                      request: 'SELECT prompt',
                      response: 'SELECT sum(sales) FROM orders',
                    },
                  },
                ],
              },
            ],
          },
        ],
      },
    } as any);

    render(<PipelineDebugPanel queryId={42} agentId={3} question="上月销售额" parseTimeMs={320} />);

    // Lazy: should not fetch until drawer is opened
    expect(spy).not.toHaveBeenCalled();

    fireEvent.click(screen.getByText('全链路调试'));

    await waitFor(() => {
      expect(spy).toHaveBeenCalledWith(42);
    });
    expect(await screen.findByText('OnePassSCSqlGenStrategy')).toBeInTheDocument();
    // Skipped nodes hidden by default
    expect(screen.queryByText('NL2PluginParser')).not.toBeInTheDocument();
  });
});

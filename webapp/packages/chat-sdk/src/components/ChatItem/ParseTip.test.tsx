import React from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import ParseTip from './ParseTip';
import { ChatContextType } from '../../common/type';

const buildParseOption = (id: number, dataSetName: string, sql: string): ChatContextType =>
  ({
    id,
    modelId: id,
    modelName: dataSetName,
    dataSet: { name: dataSetName } as any,
    queryMode: 'LLM_S2SQL',
    queryType: 'AGGREGATE' as any,
    dimensions: [],
    metrics: [],
    dimensionFilters: [],
    sqlInfo: {
      parsedS2SQL: sql,
      correctedS2SQL: sql,
      querySQL: sql,
    },
    properties: {},
  } as any);

const baseProps = {
  parseLoading: false,
  parseTip: '',
  dimensionFilters: [],
  dateInfo: undefined as any,
  entityInfo: {} as any,
  onSwitchEntity: jest.fn(),
  onFiltersChange: jest.fn(),
  onDateInfoChange: jest.fn(),
  onRefresh: jest.fn(),
  handlePresetClick: jest.fn(),
};

describe('ParseTip candidate switcher', () => {
  it('hides candidate switcher when only one parse option exists', () => {
    const option1 = buildParseOption(1, '销售数据集', 'SELECT sum(sales) FROM sales');
    render(
      <ParseTip
        {...baseProps}
        parseInfoOptions={[option1]}
        currentParseInfo={option1}
        onSelectParseInfo={jest.fn()}
      />
    );

    expect(screen.queryByText('解析方案：')).not.toBeInTheDocument();
    expect(screen.queryByText('方案 1')).not.toBeInTheDocument();
  });

  it('renders candidate switcher for multiple options and calls onSelectParseInfo on switch', () => {
    const option1 = buildParseOption(1, '销售数据集', 'SELECT sum(sales) FROM sales');
    const option2 = buildParseOption(2, '订单数据集', 'SELECT count(1) FROM orders');
    const onSelectParseInfo = jest.fn();

    render(
      <ParseTip
        {...baseProps}
        parseInfoOptions={[option1, option2]}
        currentParseInfo={option1}
        onSelectParseInfo={onSelectParseInfo}
      />
    );

    expect(screen.getByText('解析方案：')).toBeInTheDocument();
    const btn1 = screen.getByRole('button', { name: '方案 1' });
    const btn2 = screen.getByRole('button', { name: '方案 2' });
    expect(btn1).toHaveAttribute('aria-pressed', 'true');
    expect(btn2).toHaveAttribute('aria-pressed', 'false');

    fireEvent.click(btn1);
    expect(onSelectParseInfo).not.toHaveBeenCalled();

    fireEvent.click(btn2);
    expect(onSelectParseInfo).toHaveBeenCalledTimes(1);
    expect(onSelectParseInfo).toHaveBeenCalledWith(option2);
  });
});

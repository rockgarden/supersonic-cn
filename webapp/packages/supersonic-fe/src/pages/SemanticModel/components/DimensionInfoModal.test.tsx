import { act } from 'react';
import { createRoot } from 'react-dom/client';
import DimensionInfoModal from './DimensionInfoModal';
import * as dimensionService from '../service';

/**
 * DimensionInfoModal 回归测试:维度类型下拉框不再展示 primary_key/foreign_key 原始值。
 *
 * 缺陷:编辑主键/外键维度时,接口返回的 type 为 primary_key/foreign_key(语义类型)。
 * 该值经 setFormVal 回填进“类型”Select(受控组件),而 Select 只渲染 DIM_OPTIONS
 * (枚举/普通时间/数据时间),找不到匹配选项时 antd 会直接渲染原始字符串;
 * 且用户不改选直接保存时,primary_key 等非法值会原样提交。
 *
 * 修复:回填与提交均经 normalizeDimensionType 收敛为合法维度类型。
 * 本用例验证:① 下拉显示“枚举”而非原始值;② 提交载荷类型为 categorical 而非 primary_key。
 *
 * 运行前提:jsdom 测试环境(jest-environment-jsdom),并把 @/ 别名映射到 src/ 下。
 */

// ace 编辑器(react-ace)在 jsdom 下不可用,替换为普通 input,便于表单校验与提交断言
jest.mock('@/components/SqlEditor', () => {
  const ReactMock = require('react');
  return {
    __esModule: true,
    default: (props: any) =>
      ReactMock.createElement('input', {
        'data-testid': 'sql-editor',
        value: props.value ?? '',
        onChange: (e: any) => props.onChange?.(e.target.value),
      }),
  };
});

jest.mock('../service', () => ({
  createDimension: jest.fn(async () => ({ code: 200, msg: 'ok', data: { id: 1 } })),
  updateDimension: jest.fn(async () => ({ code: 200, msg: 'ok', data: { id: 1 } })),
  mockDimensionAlias: jest.fn(async () => ({ code: 200, data: [] })),
  mockDimensionDescription: jest.fn(async () => ({ code: 200, data: '' })),
  batchCreateTag: jest.fn(async () => ({ code: 200 })),
  batchDeleteTag: jest.fn(async () => ({ code: 200 })),
}));

// 模拟“历史遗留”的主键语义维度:接口返回 type 为 primary_key
const PRIMARY_KEY_DIMENSION = {
  id: 11,
  modelId: 1,
  name: '用户ID',
  bizName: 'user_id',
  type: 'primary_key',
  sensitiveLevel: 0,
  description: '用户主键',
  expr: 'user_id',
};

let container: HTMLDivElement | null = null;
// 避免在类型注解中引用导入绑定(umi 的 babel fallback 无法处理)
let root: { unmount: () => void; render: (node: any) => void } | null = null;

const renderModal = async (dimensionItem?: any) => {
  container = document.createElement('div');
  document.body.appendChild(container);
  root = createRoot(container);
  await act(async () => {
    root!.render(
      <DimensionInfoModal
        modelId={1}
        domainId={1}
        bindModalVisible
        dimensionItem={dimensionItem}
        dataSourceList={[]}
        onCancel={() => {}}
        onSubmit={() => {}}
      />,
    );
  });
};

/** 读取“类型”FormItem 内 Select 当前选中项展示文本(排除 hidden 的语义类型项) */
const getTypeSelectText = (): string => {
  const items = Array.from(document.querySelectorAll<HTMLElement>('.ant-form-item'));
  const typeItem = items.find((item) => {
    if (item.classList.contains('ant-form-item-hidden')) {
      return false;
    }
    const label = item
      .querySelector('.ant-form-item-label')
      ?.textContent?.replace(/\s+/g, '')
      .trim();
    return label === '类型';
  });
  return typeItem?.querySelector('.ant-select-selection-item')?.textContent?.trim() ?? '';
};

describe('DimensionInfoModal 维度类型展示', () => {
  beforeAll(() => {
    // antd v5 依赖的浏览器 API 在 jsdom 下不可用,统一补齐
    Object.defineProperty(window, 'matchMedia', {
      writable: true,
      value: (query: string) => ({
        matches: false,
        media: query,
        onchange: null,
        addListener: () => {},
        removeListener: () => {},
        addEventListener: () => {},
        removeEventListener: () => {},
        dispatchEvent: () => false,
      }),
    });
    (global as any).ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    };
    (global as any).IS_REACT_ACT_ENVIRONMENT = true;
    if (!Element.prototype.scrollIntoView) {
      (Element.prototype as any).scrollIntoView = () => {};
    }
  });

  beforeEach(() => {
    document.body.innerHTML = '';
    (dimensionService.updateDimension as jest.Mock).mockClear();
    (dimensionService.createDimension as jest.Mock).mockClear();
  });

  afterEach(() => {
    act(() => {
      root?.unmount();
    });
    container?.remove();
    container = null;
    root = null;
    document.body.innerHTML = '';
  });

  it('主键语义维度(primary_key)回填后,类型下拉显示“枚举”而非原始值', async () => {
    await renderModal({ ...PRIMARY_KEY_DIMENSION });

    expect(getTypeSelectText()).toBe('枚举');
    // 整个页面都不应再出现 primary_key / foreign_key 原始值
    expect(document.body.textContent).not.toContain('primary_key');
    expect(document.body.textContent).not.toContain('foreign_key');
  });

  it('普通时间维度(time)回填后,类型下拉显示“普通时间”', async () => {
    await renderModal({ ...PRIMARY_KEY_DIMENSION, type: 'time' });

    expect(getTypeSelectText()).toBe('普通时间');
    expect(document.body.textContent).not.toContain('primary_key');
  });

  it('提交主键维度时,不改动类型直接保存,载荷类型被收敛为 categorical', async () => {
    await renderModal({ ...PRIMARY_KEY_DIMENSION });

    const finishBtn = document.querySelector<HTMLButtonElement>(
      '.ant-modal-footer .ant-btn-primary',
    );
    expect(finishBtn).not.toBeNull();
    await act(async () => {
      finishBtn!.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }));
    });

    // 编辑场景走 updateDimension
    expect(dimensionService.updateDimension).toHaveBeenCalledTimes(1);
    const payload = (dimensionService.updateDimension as jest.Mock).mock.calls[0][0];
    expect(payload.type).toBe('categorical');
    expect(payload.type).not.toBe('primary_key');
  });
});

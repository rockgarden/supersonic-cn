declare module 'slash2';
declare module '*.css';
declare module '*.less';
declare module '*.scss';
declare module '*.sass';
declare module '*.svg';
declare module '*.png';
declare module '*.jpg';
declare module '*.jpeg';
declare module '*.gif';
declare module '*.bmp';
declare module '*.tiff';
declare module 'omit.js';
declare module 'numeral';
declare module '@antv/data-set';
declare module 'react-fittext';
declare module 'bizcharts-plugin-slider';
declare module 'react-split-pane/lib/Pane';
declare module 'ace-builds/src-min-noconflict/ext-language_tools';
declare module 'nprogress';

declare module 'react-split-pane' {
  import * as React from 'react';

  export type Size = string | number;
  export interface Props {
    allowResize?: boolean;
    className?: string;
    primary?: 'first' | 'second';
    minSize?: Size;
    maxSize?: Size;
    defaultSize?: Size;
    size?: Size;
    split?: 'vertical' | 'horizontal';
    onDragStarted?: () => void;
    onDragFinished?: () => void;
    onChange?: (newSize: number) => void;
    onResizerClick?: (event: MouseEvent) => void;
    onResizerDoubleClick?: (event: MouseEvent) => void;
    style?: React.CSSProperties;
    resizerStyle?: React.CSSProperties;
    paneStyle?: React.CSSProperties;
    pane1Style?: React.CSSProperties;
    pane2Style?: React.CSSProperties;
    resizerClassName?: string;
    step?: number;
    children?: React.ReactNode;
  }
  export interface State {
    active: boolean;
    resized: boolean;
  }
  declare class SplitPane extends React.Component<Props, State> {
    constructor();
    static defaultProps: Props;
  }
  export { SplitPane as default };
}

declare const REACT_APP_ENV: 'test' | 'dev' | 'pre' | false;

declare interface Window {
  RUNNING_ENV: 'headless' | 'chat';
}

type Result<T> = {
  code: number;
  data: T;
  msg: string;
};

// 新请求器下的超音数分页接口声明泛型
type TPaginationResponse<T> = {
  content: (T & AuthSdkType.AuthCodesItem)[];
  current: number;
  pageSize: number;
  total: number;
};

type ColumnType = {
  name: string;
  type: string;
};

type Pagination = {
  current?: number;
  pageSize?: number;
  sort?: string;
  orderCondition?: string;
};

type PromiseSettledList = PromiseSettledItem[];

type PaginationResponse<T> = Result<{
  content: (T & AuthSdkType.AuthCodesItem)[];
  current: number;
  pageSize: number;
  total: number;
}>;

type OptionsItem = {
  value: string | number;
  label: string;
};

import React, { useState } from 'react';
import { format } from 'sql-formatter';
import { CopyToClipboard } from 'react-copy-to-clipboard';
import { Button, Tag, message } from 'antd';
import { CopyOutlined } from '@ant-design/icons';
import { TraceArtifactType } from '../../common/type';

const safeFormatSql = (raw?: string): string => {
  if (!raw) {
    return '';
  }
  try {
    return format(raw);
  } catch {
    return raw;
  }
};

const CopyBtn: React.FC<{ text: string }> = ({ text }) => (
  <CopyToClipboard
    text={text}
    onCopy={(_, ok) => (ok ? message.success('已复制', 1) : message.error('复制失败', 1))}
  >
    <Button type="link" size="small" icon={<CopyOutlined />} className="ss-debug-copy-btn">
      复制
    </Button>
  </CopyToClipboard>
);

const CollapsibleBlock: React.FC<{ label: string; content: string; defaultOpen?: boolean }> = ({
  label,
  content,
  defaultOpen = false,
}) => {
  const [open, setOpen] = useState(defaultOpen);
  return (
    <div className="ss-debug-subblock">
      <div className="ss-debug-subblock-header" onClick={() => setOpen(!open)}>
        <span>
          {open ? '▾' : '▸'} {label} ({content.length} 字符)
        </span>
        <span onClick={e => e.stopPropagation()}>
          <CopyBtn text={content} />
        </span>
      </div>
      {open && <pre className="ss-debug-pre">{content}</pre>}
    </div>
  );
};

const TraceArtifactView: React.FC<{ artifact: TraceArtifactType }> = ({ artifact }) => {
  const { title, type, data } = artifact;
  if (data == null) {
    return null;
  }

  if (type === 'sql' && typeof data === 'string') {
    const formatted = safeFormatSql(data);
    return (
      <div className="ss-debug-artifact">
        <div className="ss-debug-artifact-header">
          <span>{title}</span>
          <CopyBtn text={formatted} />
        </div>
        <pre className="ss-debug-pre ss-debug-sql-pre">{formatted}</pre>
      </div>
    );
  }

  if (type === 'sql_diff' && typeof data === 'object') {
    const before = safeFormatSql(data.before || '');
    const after = safeFormatSql(data.after || '');
    return (
      <div className="ss-debug-artifact">
        <div className="ss-debug-artifact-header">
          <span>{title}</span>
        </div>
        <div className="ss-debug-diff-grid">
          <div>
            <div className="ss-debug-diff-label">
              <Tag color="default">修正前</Tag>
              <CopyBtn text={before} />
            </div>
            <pre className="ss-debug-pre ss-debug-sql-pre">{before}</pre>
          </div>
          <div>
            <div className="ss-debug-diff-label">
              <Tag color="blue">修正后</Tag>
              <CopyBtn text={after} />
            </div>
            <pre className="ss-debug-pre ss-debug-sql-pre">{after}</pre>
          </div>
        </div>
      </div>
    );
  }

  if (type === 'llm_io' && typeof data === 'object') {
    const reqText = data.request ? String(data.request) : '';
    const respText = data.response ? String(data.response) : '';
    return (
      <div className="ss-debug-artifact">
        <div className="ss-debug-artifact-header">
          <span>{title}</span>
          {data.promptMeta && <Tag color="purple">{String(data.promptMeta)}</Tag>}
        </div>
        {reqText && <CollapsibleBlock label="Prompt 输入" content={reqText} />}
        {respText && <CollapsibleBlock label="模型输出" content={respText} defaultOpen />}
      </div>
    );
  }

  if (type === 'kv' && typeof data === 'object') {
    return (
      <div className="ss-debug-artifact">
        <div className="ss-debug-artifact-header">{title}</div>
        <div className="ss-debug-kv-list">
          {Object.entries(data).map(([k, v]) => (
            <div className="ss-debug-kv-row" key={k}>
              <span className="ss-debug-kv-key">{k}</span>
              <span className="ss-debug-kv-val">
                {typeof v === 'object' ? JSON.stringify(v) : String(v)}
              </span>
            </div>
          ))}
        </div>
      </div>
    );
  }

  const text = typeof data === 'string' ? data : JSON.stringify(data, null, 2);
  return (
    <div className="ss-debug-artifact">
      <div className="ss-debug-artifact-header">
        <span>{title}</span>
        <CopyBtn text={text} />
      </div>
      <pre className="ss-debug-pre">{text}</pre>
    </div>
  );
};

export default TraceArtifactView;

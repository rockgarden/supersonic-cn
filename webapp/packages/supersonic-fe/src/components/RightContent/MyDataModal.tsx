import { forwardRef, useImperativeHandle, useMemo, useState } from 'react';
import { Empty, Input, Modal, Select, Space, Table, Tag, Tooltip } from 'antd';
import { useBoolean } from 'ahooks';
import { SearchOutlined } from '@ant-design/icons';
import { getMyDataList } from '@/pages/SemanticModel/service';
import { toDatasetEditPage } from '@/pages/SemanticModel/utils';
import type { ColumnsType } from 'antd/es/table';

export interface IRef {
  open: () => void;
  close: () => void;
}

interface IMyDataItem {
  id: number;
  name: string;
  bizName: string;
  description?: string;
  domainId: number;
  domainName?: string;
  authorized: boolean;
  adminPermission: boolean;
  createdBy?: string;
}

const MyDataModal = forwardRef<IRef>((_, ref) => {
  const [open, { setTrue: openModal, setFalse: closeModal }] = useBoolean(false);
  const [loading, setLoading] = useState(false);
  const [dataSource, setDataSource] = useState<IMyDataItem[]>([]);
  const [keyword, setKeyword] = useState('');
  const [authFilter, setAuthFilter] = useState<'all' | 'authorized' | 'unauthorized'>('all');
  const [adminFilter, setAdminFilter] = useState<'all' | 'admin' | 'viewer'>('all');

  useImperativeHandle(ref, () => ({
    open: () => {
      openModal();
      fetchData();
    },
    close: () => {
      closeModal();
    },
  }));

  const fetchData = async () => {
    setLoading(true);
    try {
      const res: any = await getMyDataList();
      if (res && res.code === 200) {
        setDataSource(res.data || []);
      } else {
        setDataSource([]);
      }
    } catch (error) {
      setDataSource([]);
    } finally {
      setLoading(false);
    }
  };

  const filteredList = useMemo(() => {
    let list = dataSource;
    if (keyword) {
      const kw = keyword.trim().toLowerCase();
      list = list.filter(
        (item) =>
          item.name?.toLowerCase().includes(kw) || item.bizName?.toLowerCase().includes(kw),
      );
    }
    if (authFilter === 'authorized') {
      list = list.filter((item) => item.authorized);
    } else if (authFilter === 'unauthorized') {
      list = list.filter((item) => !item.authorized);
    }
    if (adminFilter === 'admin') {
      list = list.filter((item) => item.adminPermission);
    } else if (adminFilter === 'viewer') {
      list = list.filter((item) => !item.adminPermission);
    }
    return list;
  }, [dataSource, keyword, authFilter, adminFilter]);

  const groupedList = useMemo(() => {
    const groupMap = new Map<string, IMyDataItem[]>();
    filteredList.forEach((item) => {
      const key = item.domainName || '未分类';
      if (!groupMap.has(key)) {
        groupMap.set(key, []);
      }
      groupMap.get(key)!.push(item);
    });
    return Array.from(groupMap.entries());
  }, [filteredList]);

  const authorizedCount = useMemo(
    () => dataSource.filter((item) => item.authorized).length,
    [dataSource],
  );

  const columns: ColumnsType<IMyDataItem> = [
    {
      title: '数据集名称',
      dataIndex: 'name',
      width: 220,
      render: (text, record) => (
        <Tooltip title={record.description}>
          <span>{text}</span>
        </Tooltip>
      ),
    },
    {
      title: '英文名',
      dataIndex: 'bizName',
      width: 180,
      ellipsis: true,
    },
    {
      title: '授权状态',
      dataIndex: 'authorized',
      width: 110,
      render: (_, record) =>
        record.authorized ? (
          <Tag color="success">已授权</Tag>
        ) : (
          <Tag>未授权</Tag>
        ),
    },
    {
      title: '身份',
      dataIndex: 'adminPermission',
      width: 110,
      render: (_, record) =>
        record.adminPermission ? <Tag color="processing">管理员</Tag> : <Tag>普通用户</Tag>,
    },
    {
      title: '操作',
      key: 'action',
      width: 120,
      render: (_, record) =>
        record.adminPermission ? (
          <a
            onClick={() => {
              closeModal();
              toDatasetEditPage(record.domainId, record.id);
            }}
          >
            编辑
          </a>
        ) : (
          <span style={{ color: '#00000040' }}>无权限</span>
        ),
    },
  ];

  return (
    <Modal
      title="我的数据"
      open={open}
      onCancel={closeModal}
      width={960}
      footer={false}
      destroyOnClose
    >
      <Space style={{ marginBottom: 16 }} wrap>
        <Input
          allowClear
          prefix={<SearchOutlined />}
          placeholder="搜索数据集名称 / 英文名"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          style={{ width: 260 }}
        />
        <Select
          value={authFilter}
          onChange={setAuthFilter}
          style={{ width: 130 }}
          options={[
            { value: 'all', label: '全部授权状态' },
            { value: 'authorized', label: '已授权' },
            { value: 'unauthorized', label: '未授权' },
          ]}
        />
        <Select
          value={adminFilter}
          onChange={setAdminFilter}
          style={{ width: 130 }}
          options={[
            { value: 'all', label: '全部身份' },
            { value: 'admin', label: '管理员' },
            { value: 'viewer', label: '普通用户' },
          ]}
        />
        <span style={{ color: 'rgba(0, 0, 0, 0.45)' }}>
          共 {filteredList.length} 个数据集，其中已授权 {authorizedCount} 个
        </span>
      </Space>
      {groupedList.length === 0 ? (
        <Empty description="暂无数据集" style={{ padding: '32px 0' }} />
      ) : (
        groupedList.map(([domainName, list]) => (
          <div key={domainName} style={{ marginBottom: 16 }}>
            <div
              style={{
                padding: '6px 12px',
                background: '#fafafa',
                border: '1px solid #f0f0f0',
                borderRadius: '6px 6px 0 0',
                fontWeight: 600,
              }}
            >
              {domainName}
              <span style={{ color: 'rgba(0, 0, 0, 0.45)', fontWeight: 400, marginLeft: 8 }}>
                {list.length} 个数据集
              </span>
            </div>
            <Table<IMyDataItem>
              rowKey="id"
              size="small"
              columns={columns}
              dataSource={list}
              loading={loading}
              pagination={false}
              style={{ border: '1px solid #f0f0f0', borderTop: 'none', borderRadius: '0 0 6px 6px' }}
            />
          </div>
        ))
      )}
    </Modal>
  );
});

export default MyDataModal;

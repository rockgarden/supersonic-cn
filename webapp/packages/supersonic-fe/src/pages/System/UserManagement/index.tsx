import type { ActionType, ProColumns } from '@ant-design/pro-components';
import { ProTable } from '@ant-design/pro-components';
import { Button, message, Modal, Popconfirm, Space, Tag, Tooltip } from 'antd';
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
import { useModel } from '@umijs/max';
import { deleteUser, getUserList } from '@/services/user';
import type { UserItem } from '@/services/user';
import UserModal from './UserModal';
import dayjs from 'dayjs';
import { useBoolean } from 'ahooks';

export interface IRef {
  open: () => void;
  close: () => void;
}

const UserManagement = forwardRef<IRef>((_, ref) => {
  const { initialState = {} } = useModel('@@initialState');
  const { currentUser = {} } = initialState as any;

  // 目标用户是否为当前登录用户：优先按 id 精确匹配，兜底按用户名匹配
  const isSelf = (record: UserItem) => {
    const targetName = currentUser?.name || currentUser?.staffName;
    if (currentUser?.id != null) {
      return record.id === currentUser.id;
    }
    return !!targetName && record.name === targetName;
  };

  const [open, { setTrue: openModal, setFalse: closeModal }] = useBoolean(false);
  const [createModalVisible, setCreateModalVisible] = useState<boolean>(false);
  const [editingUser, setEditingUser] = useState<UserItem>();
  const actionRef = useRef<ActionType>();

  useImperativeHandle(ref, () => ({
    open: () => {
      openModal();
    },
    close: () => {
      closeModal();
    },
  }));

  const columns: ProColumns<UserItem>[] = [
    {
      dataIndex: 'id',
      title: 'ID',
      search: false,
      width: 80,
    },
    {
      dataIndex: 'name',
      title: '用户名',
    },
    {
      dataIndex: 'displayName',
      title: '显示名称',
      search: false,
    },
    {
      dataIndex: 'email',
      title: '邮箱',
      search: false,
    },
    {
      dataIndex: 'isAdmin',
      title: '管理员',
      search: false,
      render: (_, record) => (record.isAdmin === 1 ? <Tag color="red">是</Tag> : <Tag>否</Tag>),
    },
    {
      dataIndex: 'lastLogin',
      title: '最近登录',
      search: false,
      render: (value: any) => (value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '-'),
    },
    {
      title: '操作',
      valueType: 'option',
      width: 120,
      render: (_, record) => {
        const self = isSelf(record);
        const deleteBtn = self ? (
          <a
            style={{ color: 'rgba(0, 0, 0, 0.25)', cursor: 'not-allowed', pointerEvents: 'none' }}
          >
            删除
          </a>
        ) : (
          <Popconfirm
            title="确认删除该用户？"
            okText="是"
            cancelText="否"
            onConfirm={async () => {
              const { code, msg } = await deleteUser(record.id);
              if (code !== 200) {
                message.error(msg);
                return;
              }
              message.success('删除成功');
              actionRef.current?.reload();
            }}
          >
            <a>删除</a>
          </Popconfirm>
        );
        return (
          <Space>
            <a
              onClick={() => {
                setEditingUser(record);
                setCreateModalVisible(true);
              }}
            >
              编辑
            </a>
            {self ? (
              <Tooltip title="当前登录用户不可删除">{deleteBtn}</Tooltip>
            ) : (
              deleteBtn
            )}
          </Space>
        );
      },
    },
  ];

  return (
    <Modal
      title="用户管理"
      open={open}
      onCancel={closeModal}
      width={1200}
      footer={false}
      destroyOnClose
    >
      <ProTable<UserItem>
        headerTitle={false}
        actionRef={actionRef}
        rowKey="id"
        columns={columns}
        request={async (params) => {
          const { code, data } = await getUserList({
            name: (params as any)?.name,
          });
          if (code !== 200) {
            return { data: [], success: false };
          }
          return { data: data || [], success: true };
        }}
        search={{
          labelWidth: 'auto',
        }}
        pagination={{ pageSize: 10 }}
        options={{ reload: true, density: false, fullScreen: false }}
        toolBarRender={() => [
          <Button
            key="create"
            type="primary"
            onClick={() => {
              setEditingUser(undefined);
              setCreateModalVisible(true);
            }}
          >
            新增用户
          </Button>,
        ]}
      />
      {createModalVisible && (
        <UserModal
          open={createModalVisible}
          currentUser={editingUser}
          onCancel={() => {
            setCreateModalVisible(false);
          }}
          onSubmit={() => {
            setCreateModalVisible(false);
            actionRef.current?.reload();
          }}
        />
      )}
    </Modal>
  );
});

export default UserManagement;

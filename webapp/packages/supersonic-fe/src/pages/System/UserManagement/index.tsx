import type { ActionType, ProColumns } from '@ant-design/pro-components';
import { ProTable } from '@ant-design/pro-components';
import { Button, message, Modal, Popconfirm, Space, Tag } from 'antd';
import { forwardRef, useImperativeHandle, useRef, useState } from 'react';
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
  const [open, { setTrue: openModal, setFalse: closeModal }] = useBoolean(false);
  const [createModalVisible, setCreateModalVisible] = useState<boolean>(false);
  const [currentUser, setCurrentUser] = useState<UserItem>();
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
      render: (_, record) => (
        <Space>
          <a
            onClick={() => {
              setCurrentUser(record);
              setCreateModalVisible(true);
            }}
          >
            编辑
          </a>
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
        </Space>
      ),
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
              setCurrentUser(undefined);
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
          currentUser={currentUser}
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

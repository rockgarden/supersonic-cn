import React, { useEffect } from 'react';
import { Form, Input, message, Modal, Select } from 'antd';
import { addUser, updateUser } from '@/services/user';
import type { UserItem } from '@/services/user';
import CryptoJS from 'crypto-js';
import { encryptPassword } from '@/utils/utils';

const FormItem = Form.Item;

const encryptKey: any = CryptoJS.enc.Utf8.parse('supersonic@2024');

interface Props {
  open: boolean;
  currentUser?: UserItem;
  onCancel: () => void;
  onSubmit: () => void;
}

const UserModal: React.FC<Props> = ({ open, currentUser, onCancel, onSubmit }) => {
  const [form] = Form.useForm();
  const isEdit = !!currentUser;

  useEffect(() => {
    if (open) {
      form.resetFields();
      if (currentUser) {
        form.setFieldsValue({
          id: currentUser.id,
          name: currentUser.name,
          displayName: currentUser.displayName,
          email: currentUser.email,
          isAdmin: currentUser.isAdmin,
        });
      }
    }
  }, [open, currentUser]);

  const handleOk = async () => {
    const values = await form.validateFields();
    if (isEdit) {
      const { code, msg } = await updateUser({
        id: currentUser!.id,
        name: values.name,
        displayName: values.displayName,
        email: values.email,
        isAdmin: values.isAdmin,
      });
      if (code !== 200) {
        message.error(msg);
        return;
      }
    } else {
      const { code, msg } = await addUser({
        name: values.name,
        password: encryptPassword(values.password, encryptKey),
        displayName: values.displayName,
        email: values.email,
      });
      if (code !== 200) {
        message.error(msg);
        return;
      }
    }
    message.success(isEdit ? '编辑成功' : '新增成功');
    onSubmit();
  };

  return (
    <Modal
      title={isEdit ? '编辑用户' : '新增用户'}
      open={open}
      onOk={handleOk}
      onCancel={onCancel}
      destroyOnClose
    >
      <Form form={form} labelCol={{ span: 5 }} wrapperCol={{ span: 17 }}>
        <FormItem name="id" hidden>
          <Input />
        </FormItem>
        <FormItem name="name" label="用户名" rules={[{ required: true, message: '请输入用户名' }]}>
          <Input placeholder="请输入用户名" disabled={isEdit} />
        </FormItem>
        {!isEdit && (
          <FormItem
            name="password"
            label="密码"
            rules={[
              { required: true, message: '请输入密码' },
              { min: 6, max: 10, message: '密码须在6-10字符之间' },
            ]}
          >
            <Input.Password placeholder="请输入密码" />
          </FormItem>
        )}
        <FormItem name="displayName" label="显示名称">
          <Input placeholder="请输入显示名称" />
        </FormItem>
        <FormItem
          name="email"
          label="邮箱"
          rules={[{ type: 'email', message: '请输入正确的邮箱' }]}
        >
          <Input placeholder="请输入邮箱" />
        </FormItem>
        {isEdit && (
          <FormItem name="isAdmin" label="管理员" initialValue={0}>
            <Select
              style={{ width: '100%' }}
              options={[
                { label: '否', value: 0 },
                { label: '是', value: 1 },
              ]}
            />
          </FormItem>
        )}
      </Form>
    </Modal>
  );
};

export default UserModal;

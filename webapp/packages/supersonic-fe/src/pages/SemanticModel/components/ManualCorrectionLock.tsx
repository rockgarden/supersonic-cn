import React from 'react';
import { Button, Checkbox, Form, Tooltip } from 'antd';
import type { FormInstance } from 'antd/lib/form';
import { LockOutlined, UnlockOutlined } from '@ant-design/icons';

type NamePath = string | number | (string | number)[];

type Props = {
  form: FormInstance;
  name: NamePath;
  fieldLabel: string;
};

export const ManualCorrectionLockField: React.FC<{ name: NamePath }> = ({ name }) => (
  <Form.Item name={name} valuePropName="checked" hidden>
    <Checkbox />
  </Form.Item>
);

const ManualCorrectionLock: React.FC<Props> = ({ form, name, fieldLabel }) => {
  const locked = Form.useWatch(name, form);
  return (
    <Tooltip
      title={
        locked
          ? `已锁定${fieldLabel}，智能填充不会覆盖此内容。点击解锁`
          : `锁定${fieldLabel}后，智能填充不会覆盖此内容`
      }
    >
      <Button
        type="text"
        size="small"
        icon={locked ? <LockOutlined /> : <UnlockOutlined />}
        aria-pressed={!!locked}
        aria-label={locked ? `解锁${fieldLabel}` : `锁定${fieldLabel}`}
        onClick={() => form.setFieldValue(name, !locked)}
      >
        {locked ? '解锁' : '锁定'}
      </Button>
    </Tooltip>
  );
};

export default ManualCorrectionLock;

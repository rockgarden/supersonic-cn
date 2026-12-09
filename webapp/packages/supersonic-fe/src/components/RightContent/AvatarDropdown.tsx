import React, { useRef } from 'react';
import {
  DatabaseOutlined,
  LogoutOutlined,
  KeyOutlined,
  UnlockOutlined,
  UserOutlined,
} from '@ant-design/icons';
import { useModel } from '@umijs/max';
import HeaderDropdown from '../HeaderDropdown';
import styles from './index.less';
import TMEAvatar from '../TMEAvatar';
import { AUTH_TOKEN_KEY } from '@/common/constants';
import ChangePasswordModal, { IRef as IRefChangePasswordModal } from './ChangePasswordModal';
import AccessTokensModal, { IRef as IAccessTokensModalRef } from './AccessTokensModal';
import MyDataModal, { IRef as IMyDataModalRef } from './MyDataModal';
import UserManagementModal, { IRef as IRefUserManagement } from '@/pages/System/UserManagement';
import { history } from '@umijs/max';

export type GlobalHeaderRightProps = {
  menu?: boolean;
  onClickLogin?: () => void;
};

/**
 * 退出登录
 * 并返回到首页
 */
const loginOut = async () => {
  localStorage.removeItem(AUTH_TOKEN_KEY);
  history.push('/login');
  window.location.reload();
};

const { APP_TARGET } = process.env;

const AvatarDropdown: React.FC<GlobalHeaderRightProps> = () => {
  const { initialState = {}, setInitialState } = useModel('@@initialState');
  const { currentUser = {} } = initialState as any;
  const changePasswordModalRef = useRef<IRefChangePasswordModal>(null);
  const accessTokensModalRef = useRef<IAccessTokensModalRef>(null);
  const myDataModalRef = useRef<IMyDataModalRef>(null);
  const userManagementModalRef = useRef<IRefUserManagement>(null);

  const handleAccessToken = () => {
    accessTokensModalRef.current?.open();
  };

  const handleMyData = () => {
    myDataModalRef.current?.open();
  };

  const handleChangePassword = () => {
    changePasswordModalRef.current?.open();
  };

  const handleUserManagement = () => {
    userManagementModalRef.current?.open();
  };

  // 仅管理员可见（后端 User.isSuperAdmin 序列化为 superAdmin）
  const isAdmin = !!currentUser?.superAdmin;

  const items = [
    ...(isAdmin
      ? [
          {
            label: (
              <>
                <UserOutlined />
                用户管理
              </>
            ),
            key: 'userManagement',
            onClick: handleUserManagement,
          },
        ]
      : []),
    {
      label: (
        <>
          <DatabaseOutlined />
          我的数据
        </>
      ),
      key: 'myData',
      onClick: handleMyData,
    },
    {
      label: (
        <>
          <KeyOutlined />
          访问令牌
        </>
      ),
      key: 'accessToken',
      onClick: handleAccessToken,
    },
    {
      label: (
        <>
          <UnlockOutlined />
          修改密码
        </>
      ),
      key: 'changePassword',
      onClick: handleChangePassword,
    },
    {
      label: (
        <>
          <LogoutOutlined />
          退出登录
        </>
      ),
      onClick: (event: any) => {
        const { key } = event;
        if (key === 'logout' && initialState) {
          loginOut().then(() => {
            setInitialState({ ...initialState, currentUser: undefined });
          });
          return;
        }
      },
      key: 'logout',
    },
  ];
  return (
    <>
      <HeaderDropdown
        menu={{
          items,
        }}
        disabled={APP_TARGET === 'inner'}
      >
        <span className={`${styles.action} ${styles.account}`}>
          <TMEAvatar className={styles.avatar} size="small" staffName={currentUser.staffName} />
          <span className={styles.userName}>{currentUser.staffName}</span>
        </span>
      </HeaderDropdown>
      <ChangePasswordModal ref={changePasswordModalRef} />
      <AccessTokensModal ref={accessTokensModalRef} />
      <MyDataModal ref={myDataModalRef} />
      <UserManagementModal ref={userManagementModalRef} />
    </>
  );
};

export default AvatarDropdown;

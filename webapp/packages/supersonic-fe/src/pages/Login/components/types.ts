export type RegisterFormDetail = {
  password: string; // 密码
  name: string; // 用户名
  email?: string;
};

export type ResetPasswordFormDetail = {
  password: string;
  passwordConfirm: string;
};

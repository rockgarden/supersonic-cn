import { message } from 'antd';
import type { FormInstance } from 'antd';

type NamePath = string | number | (string | number)[];

const DEFAULT_ERROR_MSG = '大语言模型解析异常';

export type ManualCorrectionGenerateResponse = {
  code: number;
  data?: any;
  msg?: string;
};

export type ManualCorrectionGenerateMessages = {
  /** 字段已被人工修正锁定，AI 不覆盖时的提示 */
  locked: string;
  /** 生成成功并填充后的提示（description 类使用） */
  success?: string;
  /** 用户尚未填写名称时的警告（description 类使用） */
  requireName?: string;
  /** 请求异常时的提示（description 类提供自定义失败文案） */
  generateFailed?: string;
};

type ManualCorrectionGenerateOptions = {
  form: FormInstance;
  /** AI 生成结果的锁定标志路径 */
  lockPath: NamePath;
  /** 生成结果要填充的目标字段，如 'alias' / 'description' */
  targetField: string;
  /** 发起生成请求并返回响应，payload 的构造在此回调内完成 */
  generate: () => Promise<ManualCorrectionGenerateResponse>;
  setLoading: (loading: boolean) => void;
  messages: ManualCorrectionGenerateMessages;
  /**
   * 'alias'：将结果合并去重后写入，不提示成功；生成前不校验 name。
   * 'description'（默认）：直接赋值目标字段并提示成功；生成前校验 name 必填。
   */
  kind?: 'alias' | 'description';
  /** 生成请求抛出异常时的回调，用于补充日志等 */
  onError?: (error: unknown) => void;
};

/**
 * 抽取智能填充在"人工修正保护"下的通用逻辑：
 * 1. 字段已锁定则直接返回，不发起请求；
 * 2. 生成前校验（description 校验 name 必填）；
 * 3. 请求期间切换 loading，使用 try/finally 确保结束；
 * 4. 响应后重新校验锁定（处理异步期间用户锁定值的竞态）；
 * 5. 已锁定提示"未覆盖"，否则填充目标字段。
 */
const useManualCorrectionGenerate = ({
  form,
  lockPath,
  targetField,
  generate,
  setLoading,
  messages,
  kind = 'description',
  onError,
}: ManualCorrectionGenerateOptions) => {
  const run = async () => {
    if (form.getFieldValue(lockPath)) {
      return;
    }
    if (kind === 'description' && !form.getFieldValue('name')) {
      if (messages.requireName) {
        message.warning(messages.requireName);
      }
      return;
    }
    setLoading(true);
    try {
      const { code, data, msg } = await generate();
      if (code === 200 && (kind === 'description' ? !!data : true)) {
        if (form.getFieldValue(lockPath)) {
          message.info(messages.locked);
        } else if (kind === 'alias') {
          const existing = form.getFieldValue(targetField) || [];
          form.setFieldValue(
            targetField,
            Array.from(
              new Set([
                ...(Array.isArray(existing) ? existing : []),
                ...(Array.isArray(data) ? data : []),
              ]),
            ),
          );
        } else {
          form.setFieldValue(targetField, data);
          if (messages.success) {
            message.success(messages.success);
          }
        }
      } else {
        message.error(msg || DEFAULT_ERROR_MSG);
      }
    } catch (error) {
      if (onError) {
        onError(error);
      }
      if (messages.generateFailed) {
        message.error(messages.generateFailed);
      }
    } finally {
      setLoading(false);
    }
  };

  return run;
};

export default useManualCorrectionGenerate;

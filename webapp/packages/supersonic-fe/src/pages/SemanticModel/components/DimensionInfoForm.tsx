import { useState, useEffect, forwardRef, useImperativeHandle } from 'react';
import type { Ref } from 'react';
import { Button, Form, Input, Select, Space, Tooltip, Switch } from 'antd';
import { SENSITIVE_LEVEL_OPTIONS, TAG_DEFINE_TYPE, MANUAL_CORRECTION_KEYS } from '../constant';
import { formLayout } from '@/components/FormHelper/utils';
import SqlEditor from '@/components/SqlEditor';
import { ISemantic } from '../data';
import {
  DIM_OPTIONS,
  EnumDataSourceType,
  PARTITION_TIME_FORMATTER,
  DATE_FORMATTER,
  normalizeDimensionType,
} from '@/pages/SemanticModel/Datasource/constants';
import { InfoCircleOutlined } from '@ant-design/icons';
import {
  createDimension,
  updateDimension,
  mockDimensionAlias,
  mockDimensionDescription,
  batchCreateTag,
  batchDeleteTag,
} from '../service';
import FormItemTitle from '@/components/FormHelper/FormItemTitle';
import { message } from 'antd';
import { toModelList } from '@/pages/SemanticModel/utils';
import ManualCorrectionLock, { ManualCorrectionLockField } from './ManualCorrectionLock';
import FieldLabelWithActions from './FieldLabelWithActions';
import useManualCorrectionGenerate from './useManualCorrectionGenerate';

export type CreateFormProps = {
  modelId: number;
  domainId: number;
  dimensionItem?: ISemantic.IDimensionItem;
  onCancel?: () => void;
  onSubmit?: (values?: any) => void;
};

const FormItem = Form.Item;
const { Option } = Select;

const { TextArea } = Input;

const DimensionInfoForm = forwardRef(
  (
    { modelId, domainId, dimensionItem }: CreateFormProps,
    ref: Ref<any>,
  ) => {
    const isEdit = !!dimensionItem?.id;
    const [dimensionValueSettingList, setDimensionValueSettingList] = useState<
      ISemantic.IDimensionValueSettingItem[]
    >([]);
    const [form] = Form.useForm();
    const manualAlias = Form.useWatch(['ext', MANUAL_CORRECTION_KEYS.alias], form);
    const manualDescription = Form.useWatch(['ext', MANUAL_CORRECTION_KEYS.description], form);
    const { setFieldsValue, resetFields } = form;
    const [llmLoading, setLlmLoading] = useState<boolean>(false);
    const [descLlmLoading, setDescLlmLoading] = useState<boolean>(false);
    const [formData, setFormData] = useState<ISemantic.IDimensionItem>();

    useImperativeHandle(ref, () => ({
      onSave: () => {
        return handleSubmit();
      },
    }));

    const handleSubmit = async (dimValueMaps?: ISemantic.IDimensionValueSettingItem[]) => {
      const fieldsValue = await form.validateFields();
      await saveDimension({
        ...fieldsValue,
        dimValueMaps: dimValueMaps || dimensionValueSettingList,
        alias: Array.isArray(fieldsValue.alias) ? fieldsValue.alias.join(',') : '',
      });
    };

    const saveDimension = async (fieldsValue: any) => {
      const queryParams = {
        modelId: isEdit ? dimensionItem.modelId : modelId,
        ...fieldsValue,
        // 维度类型只允许维度自身的枚举/时间类型，历史数据中的primary_key等语义类型统一收敛
        type: normalizeDimensionType(fieldsValue.type),
      };
      let saveDimensionQuery = createDimension;
      if (queryParams.id) {
        saveDimensionQuery = updateDimension;
      }
      const { code, msg, data } = await saveDimensionQuery(queryParams);
      if (code === 200) {
        if (queryParams.isTag) {
          queryBatchExportTag(data.id || dimensionItem?.id);
        }
        if (dimensionItem?.id && !queryParams.isTag) {
          queryBatchDeleteTag(dimensionItem);
        }
        if (!isEdit) {
          toModelList(domainId, modelId, 'dimension');
        }
        message.success('保存维度成功');

        return;
      }
      message.error(msg);
    };

    const queryBatchDeleteTag = async (dimensionItem: ISemantic.IDimensionItem) => {
      const { code, msg } = await batchDeleteTag([
        {
          itemIds: [dimensionItem.id],
          tagDefineType: TAG_DEFINE_TYPE.DIMENSION,
        },
      ]);
      if (code === 200) {
        return;
      }
      message.error(msg);
    };

    const queryBatchExportTag = async (id: number) => {
      const { code, msg } = await batchCreateTag([
        { itemId: id, tagDefineType: TAG_DEFINE_TYPE.DIMENSION },
      ]);

      if (code === 200) {
        return;
      }
      message.error(msg);
    };

    const setFormVal = () => {
      if (dimensionItem) {
        const { alias } = dimensionItem;
        const dimensionData = {
          ...dimensionItem,
          type: normalizeDimensionType(dimensionItem.type),
          alias: alias && alias.trim() ? alias.split(',') : [],
        };
        setFieldsValue(dimensionData);
        setFormData({ ...dimensionData, alias });
      }
    };

    useEffect(() => {
      if (dimensionItem) {
        setFormVal();
        if (Array.isArray(dimensionItem.dimValueMaps)) {
          setDimensionValueSettingList(dimensionItem.dimValueMaps);
        } else {
          setDimensionValueSettingList([]);
        }
      } else {
        resetFields();
      }
    }, [dimensionItem]);

    const generatorDimensionAlias = useManualCorrectionGenerate({
      form,
      lockPath: ['ext', MANUAL_CORRECTION_KEYS.alias],
      targetField: 'alias',
      kind: 'alias',
      messages: { locked: '维度别名已锁定，未覆盖' },
      generate: async () => {
        const fieldsValue = await form.validateFields();
        return mockDimensionAlias({
          ...dimensionItem,
          ...fieldsValue,
          alias: fieldsValue.alias?.join(','),
        });
      },
      setLoading: setLlmLoading,
    });

    const generatorDimensionDescription = useManualCorrectionGenerate({
      form,
      lockPath: ['ext', MANUAL_CORRECTION_KEYS.description],
      targetField: 'description',
      messages: {
        locked: '维度描述已锁定，未覆盖',
        success: '维度描述已生成',
        requireName: '请先输入维度名称',
        generateFailed: '生成维度描述失败，请稍后重试',
      },
      generate: async () => {
        const fieldsValue = form.getFieldsValue();
        return mockDimensionDescription({
          ...dimensionItem,
          ...fieldsValue,
          alias: Array.isArray(fieldsValue.alias) ? fieldsValue.alias.join(',') : fieldsValue.alias,
        });
      },
      setLoading: setDescLlmLoading,
    });

    const renderContent = () => {
      return (
        <>
          <FormItem hidden={true} name="id" label="ID">
            <Input placeholder="id" />
          </FormItem>
          <FormItem
            name="name"
            label="维度名称"
            rules={[{ required: true, message: '请输入维度名称' }]}
          >
            <Input placeholder="名称不可重复" />
          </FormItem>
          <FormItem
            hidden={isEdit}
            name="bizName"
            label="英文名称"
            rules={[{ required: true, message: '请输入英文名称' }]}
          >
            <Input placeholder="名称不可重复" disabled={isEdit} />
          </FormItem>
          <FormItem
            label={
              <FieldLabelWithActions
                label="别名"
                actions={
                  isEdit && (
                    <>
                      <ManualCorrectionLock
                        form={form}
                        name={['ext', MANUAL_CORRECTION_KEYS.alias]}
                        fieldLabel="维度别名"
                      />
                      <Button
                        type="link"
                        size="small"
                        loading={llmLoading}
                        disabled={manualAlias}
                        onClick={generatorDimensionAlias}
                      >
                        <Space>
                          智能填充
                          <Tooltip title="智能填充将根据维度相关信息，使用大语言模型获取维度别名">
                            <InfoCircleOutlined />
                          </Tooltip>
                        </Space>
                      </Button>
                    </>
                  )
                }
              />
            }
          >
            {isEdit && <ManualCorrectionLockField name={['ext', MANUAL_CORRECTION_KEYS.alias]} />}
            <FormItem name="alias" noStyle>
              <Select
                mode="tags"
                placeholder="输入别名后回车确认，多别名输入、复制粘贴支持英文逗号自动分隔"
                tokenSeparators={[',']}
                maxTagCount={9}
              />
            </FormItem>
          </FormItem>
          <FormItem
            name="type"
            label="类型"
            tooltip="维度类型，与模型字段的语义类型（主键/外键）无关"
            rules={[{ required: true, message: '请选择维度类型' }]}
          >
            <Select placeholder="请选择维度类型">
              {DIM_OPTIONS.map((item) => (
                <Option key={item.value} value={item.value}>
                  {item.label}
                </Option>
              ))}
            </Select>
          </FormItem>
          {formData?.type &&
            [EnumDataSourceType.PARTITION_TIME, EnumDataSourceType.TIME].includes(
              formData.type as EnumDataSourceType,
            ) && (
              <FormItem
                name={['ext', 'time_format']}
                label="时间格式"
                rules={[{ required: true, message: '请选择时间格式' }]}
                tooltip="请选择数据库中时间字段对应格式"
              >
                <Select placeholder="请选择维度类型">
                  {(formData?.type === EnumDataSourceType.TIME
                    ? DATE_FORMATTER
                    : PARTITION_TIME_FORMATTER
                  ).map((item) => (
                    <Option key={item} value={item}>
                      {item}
                    </Option>
                  ))}
                </Select>
              </FormItem>
            )}

          <FormItem
            name="semanticType"
            label="类型"
            hidden={true}
            // rules={[{ required: true, message: '请选择维度类型' }]}
          >
            <Select placeholder="请选择维度类型">
              {['CATEGORY', 'ID', 'DATE'].map((item) => (
                <Option key={item} value={item}>
                  {item}
                </Option>
              ))}
            </Select>
          </FormItem>
          <FormItem
            name="sensitiveLevel"
            label="敏感度"
            rules={[{ required: true, message: '请选择敏感度' }]}
          >
            <Select placeholder="请选择敏感度">
              {SENSITIVE_LEVEL_OPTIONS.map((item) => (
                <Option key={item.value} value={item.value}>
                  {item.label}
                </Option>
              ))}
            </Select>
          </FormItem>
          {/* <FormItem name="commonDimensionId" label="公共维度">
          <Select placeholder="请绑定公共维度" allowClear options={commonDimensionOptions} />
        </FormItem> */}
          {/* <FormItem name="defaultValues" label="默认值">
          <InfoTagList />
        </FormItem> */}
          <Form.Item
            hidden={!!!process.env.SHOW_TAG}
            label={
              <FormItemTitle
                title={`设为标签`}
                subTitle={`如果勾选，代表维度的取值都是一种'标签'，可用作对实体的圈选`}
              />
            }
            name="isTag"
            valuePropName="checked"
            getValueFromEvent={(value) => {
              return value === true ? 1 : 0;
            }}
            getValueProps={(value) => {
              return {
                checked: value === 1,
              };
            }}
          >
            <Switch />
          </Form.Item>
          <FormItem
            label={
              <FieldLabelWithActions
                label="维度描述"
                actions={
                  <>
                    <ManualCorrectionLock
                      form={form}
                      name={['ext', MANUAL_CORRECTION_KEYS.description]}
                      fieldLabel="维度描述"
                    />
                    <Button
                      type="link"
                      size="small"
                      loading={descLlmLoading}
                      disabled={manualDescription}
                      onClick={() => {
                        generatorDimensionDescription();
                      }}
                    >
                      <Space>
                        智能填充
                        <Tooltip title="将根据维度名称、别名、类型、敏感度及已有描述，使用AI大模型生成规范的业务维度描述">
                          <InfoCircleOutlined />
                        </Tooltip>
                      </Space>
                    </Button>
                  </>
                }
              />
            }
            required
          >
            <ManualCorrectionLockField name={['ext', MANUAL_CORRECTION_KEYS.description]} />
            <FormItem
              name="description"
              noStyle
              rules={[{ required: true, message: '请输入维度描述' }]}
            >
              <TextArea placeholder="请输入维度描述" rows={3} />
            </FormItem>
          </FormItem>
          <FormItem
            name="expr"
            label="表达式"
            tooltip="表达式中的字段必须在创建模型的时候被标记为日期或者维度"
            rules={[{ required: true, message: '请输入表达式' }]}
          >
            <SqlEditor height={'150px'} />
          </FormItem>
        </>
      );
    };

    return (
      <>
        <Form
          {...formLayout}
          form={form}
          onValuesChange={(value, values) => {
            setFormData(values);
          }}
        >
          {renderContent()}
        </Form>
      </>
    );
  },
);

export default DimensionInfoForm;

package com.tencent.supersonic.headless.api.pojo.response;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 我的数据 - 数据集授权总览响应体。
 * 在 DataSetResp 基础上附加当前用户的授权状态与所属主题域信息。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class DataSetAuthResp extends DataSetResp {

    /** 所属主题域名称（前端分组展示用） */
    private String domainName;

    /** 当前用户是否可查询该数据集（所有关联模型对用户可见） */
    private boolean authorized;

    /** 当前用户是否拥有该数据集的管理权限（管理员/创建者） */
    private boolean adminPermission;
}

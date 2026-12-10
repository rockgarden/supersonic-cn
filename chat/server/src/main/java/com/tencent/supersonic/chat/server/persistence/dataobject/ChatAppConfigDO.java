package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("s2_chat_app_config")
public class ChatAppConfigDO {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long agentId;

    private String appKey;

    private Integer version;

    private String status;

    private String prompt;

    private Long chatModelId;

    private Boolean enable;

    private Boolean intercept;

    private Boolean resultCorrectionEnabled;

    private Double temperature;

    private Integer selfConsistencyNumber;

    private String createdBy;

    private Date createdAt;

    private Date updatedAt;
}

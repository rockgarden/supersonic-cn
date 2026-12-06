package com.tencent.supersonic.chat.server.persistence.dataobject;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("s2_chat_debug_trace")
public class ChatDebugTraceDO {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long questionId;

    private String phase;

    private String traceJson;

    private Date createTime;
}

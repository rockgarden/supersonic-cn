package com.tencent.supersonic.chat.server.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatDebugTraceDO;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ChatDebugTraceMapper extends BaseMapper<ChatDebugTraceDO> {
}

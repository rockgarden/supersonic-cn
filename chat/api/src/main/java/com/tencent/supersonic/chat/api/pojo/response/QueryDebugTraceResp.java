package com.tencent.supersonic.chat.api.pojo.response;

import com.tencent.supersonic.common.trace.TraceNode;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QueryDebugTraceResp {
    private Long queryId;
    private Integer agentId;
    private String queryText;
    private long totalCostMs;
    private String status;
    @Builder.Default
    private List<TraceNode> phases = new ArrayList<>();
}

package com.tencent.supersonic.headless.core.pojo;

import lombok.Data;

import java.util.Map;

@Data
public class SqlQuery {
    private String sql;
    private String table;
    private boolean supportWith = true;
    private boolean withAlias = true;
    private String simplifiedSql;
    /** Snapshot of S2SQL (already bizName-converted) right before MetricExpressionParser runs. */
    private String preMetricExprSql;
    /** Metric bizName -> expanded calculation expression captured by MetricExpressionParser. */
    private Map<String, String> metricExprMap;
}

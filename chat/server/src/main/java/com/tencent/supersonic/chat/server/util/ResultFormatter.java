package com.tencent.supersonic.chat.server.util;

import com.tencent.supersonic.common.pojo.QueryColumn;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.List;
import java.util.Map;

public class ResultFormatter {

    public static final int DEFAULT_INTERPRET_MAX_ROWS = 30;

    public static String transform2TextNew(List<QueryColumn> queryColumns,
            List<Map<String, Object>> queryResults) {
        if (CollectionUtils.isEmpty(queryColumns)) {
            return "";
        }
        StringBuilder table = new StringBuilder();
        for (QueryColumn column : queryColumns) {
            String columnName = column.getName();
            table.append("| ").append(columnName).append(" ");
        }
        table.append("|\n");
        for (int i = 0; i < queryColumns.size(); i++) {
            table.append("|:---:");
        }
        table.append("|\n");
        if (queryResults == null) {
            return table.toString();
        }
        for (Map<String, Object> row : queryResults) {
            for (QueryColumn column : queryColumns) {
                String columnKey = column.getBizName();
                Object value = row.get(columnKey);
                table.append("| ").append(value != null ? value.toString() : "").append(" ");
            }
            table.append("|\n");
        }
        return table.toString();
    }

    /**
     * Format query results for LLM interpretation:
     * includes column units in headers and caps row count to avoid token explosion.
     */
    public static String transformForInterpret(List<QueryColumn> queryColumns,
            List<Map<String, Object>> queryResults, int maxRows, Long queryLimit) {
        if (CollectionUtils.isEmpty(queryColumns)) {
            return "";
        }
        int effectiveMaxRows = maxRows > 0 ? maxRows : DEFAULT_INTERPRET_MAX_ROWS;
        StringBuilder table = new StringBuilder();
        for (QueryColumn column : queryColumns) {
            table.append("| ").append(formatColumnHeader(column)).append(" ");
        }
        table.append("|\n");
        for (int i = 0; i < queryColumns.size(); i++) {
            table.append("|:---:");
        }
        table.append("|\n");
        if (CollectionUtils.isEmpty(queryResults)) {
            return table.toString();
        }
        int totalRows = queryResults.size();
        int displayRows = Math.min(totalRows, effectiveMaxRows);
        for (int i = 0; i < displayRows; i++) {
            Map<String, Object> row = queryResults.get(i);
            for (QueryColumn column : queryColumns) {
                String columnKey = column.getBizName();
                Object value = row == null ? null : row.get(columnKey);
                table.append("| ").append(value != null ? value.toString() : "").append(" ");
            }
            table.append("|\n");
        }
        if (totalRows > displayRows) {
            table.append("\n[Note: Returned ").append(totalRows)
                    .append(" rows in total; only the first ").append(displayRows)
                    .append(" rows are shown above.]");
        }
        if (queryLimit != null && queryLimit > 0 && totalRows >= queryLimit) {
            table.append("\n[Note: Result row count reached query LIMIT (").append(queryLimit)
                    .append("), so data may be truncated and not represent full totals.]");
        }
        return table.toString();
    }

    private static String formatColumnHeader(QueryColumn column) {
        String name = StringUtils.defaultIfBlank(column.getName(), column.getBizName());
        String unit = StringUtils.trimToEmpty(column.getUnit());
        if (StringUtils.isNotBlank(unit)
                && !name.contains("(" + unit + ")")
                && !name.contains("（" + unit + "）")) {
            return name + "(" + unit + ")";
        }
        return name;
    }
}

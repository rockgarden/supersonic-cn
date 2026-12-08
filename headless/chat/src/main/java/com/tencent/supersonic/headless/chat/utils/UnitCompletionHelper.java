package com.tencent.supersonic.headless.chat.utils;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.headless.chat.parser.llm.UnitCompletionSqlGenStrategy;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class UnitCompletionHelper {

    @Autowired
    private UnitCompletionSqlGenStrategy unitCompletionStrategy;

    private static UnitCompletionHelper instance;

    @PostConstruct
    public void init() {
        instance = this;
    }

    /**
     * 补全字段单位信息
     * @param fields 原始字段列表
     * @return 补全单位后的字段列表
     */
    public static List<Map<String, Object>> completeFieldUnits(List<Map<String, Object>> fields) {
        if (instance == null || instance.unitCompletionStrategy == null) {
            return fields; // 如果未初始化，则返回原始字段
        }
        return instance.unitCompletionStrategy.completeFieldUnits(fields);
    }

    public static List<Map<String, Object>> completeFieldUnits(List<Map<String, Object>> fields,
            ChatApp agentChatApp) {
        if (instance == null || instance.unitCompletionStrategy == null) {
            return fields;
        }
        return instance.unitCompletionStrategy.completeFieldUnits(fields, agentChatApp);
    }

    /**
     * 检查是否需要补全单位
     * @param fields 字段列表
     * @return 是否存在需要补全单位的字段
     */
    public static boolean hasFieldsNeedUnitCompletion(List<Map<String, Object>> fields) {
        for (Map<String, Object> field : fields) {
            String showType = (String) field.get("showType");
            String unit = (String) field.get("unit");

            if ("NUMBER".equals(showType) && (unit == null || unit.trim().isEmpty())) {
                return true;
            }
        }
        return false;
    }
}
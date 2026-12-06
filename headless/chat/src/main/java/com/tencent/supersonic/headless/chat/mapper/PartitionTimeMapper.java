package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
public class PartitionTimeMapper extends BaseMapper {

    @Override
    public boolean accept(ChatQueryContext chatQueryContext) {
        return !(chatQueryContext.getRequest().getText2SQLType().equals(Text2SQLType.ONLY_RULE)
                || chatQueryContext.getMapInfo().isEmpty());
    }

    @Override
    public void doMap(ChatQueryContext chatQueryContext) {
        Map<Long, DataSetSchema> schemaMap =
                chatQueryContext.getSemanticSchema().getDataSetSchemaMap();
        for (Map.Entry<Long, DataSetSchema> entry : schemaMap.entrySet()) {
            DataSetSchema dataSetSchema = entry.getValue();
            List<SchemaElement> timeDims = dataSetSchema.getTimeDimensions();
            List<SchemaElementMatch> matchedElements =
                    chatQueryContext.getMapInfo().getMatchedElements(entry.getKey());
            for (SchemaElement schemaElement : timeDims) {
                boolean alreadyMatched = matchedElements.stream().anyMatch(match ->
                        match != null && match.getElement() != null
                                && Objects.equals(match.getElement().getType(),
                                        schemaElement.getType())
                                && Objects.equals(match.getElement().getId(),
                                        schemaElement.getId()));
                if (!alreadyMatched) {
                    matchedElements.add(SchemaElementMatch.builder().word(schemaElement.getName())
                            .element(schemaElement).detectWord(schemaElement.getName())
                            .similarity(1.0).build());
                }
            }
        }
    }

}

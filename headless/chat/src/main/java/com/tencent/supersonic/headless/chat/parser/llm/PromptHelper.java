package com.tencent.supersonic.headless.chat.parser.llm;

import com.google.common.collect.Lists;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.DataFormatTypeEnum;
import com.tencent.supersonic.common.pojo.enums.EngineType;
import com.tencent.supersonic.common.service.ExemplarService;
import com.tencent.supersonic.common.util.StringUtil;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.util.*;
import java.util.stream.Collectors;

import static com.tencent.supersonic.common.pojo.DimensionConstants.*;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.*;

@Component
@Slf4j
public class PromptHelper {

    @Autowired
    private ParserConfig parserConfig;

    @Autowired
    private ExemplarService exemplarService;

    /*public List<List<Text2SQLExemplar>> getFewShotExemplars(LLMReq llmReq) {
        int exemplarRecallNumber =
                Integer.parseInt(parserConfig.getParameterValue(PARSER_EXEMPLAR_RECALL_NUMBER));
        int fewShotNumber =
                Integer.parseInt(parserConfig.getParameterValue(PARSER_FEW_SHOT_NUMBER));
        int selfConsistencyNumber =
                Integer.parseInt(parserConfig.getParameterValue(PARSER_SELF_CONSISTENCY_NUMBER));

        List<Text2SQLExemplar> exemplars = Lists.newArrayList();
        exemplars.addAll(llmReq.getDynamicExemplars());

        int recallSize = exemplarRecallNumber - llmReq.getDynamicExemplars().size();
        if (recallSize > 0) {
            exemplars.addAll(exemplarService.recallExemplars(llmReq.getQueryText(), recallSize));
        }

        List<List<Text2SQLExemplar>> results = new ArrayList<>();
        // use random collection of exemplars for each self-consistency inference
        for (int i = 0; i < selfConsistencyNumber; i++) {
            List<Text2SQLExemplar> shuffledList = new ArrayList<>(exemplars);
            List<Text2SQLExemplar> same = shuffledList.stream() // 相似度极高的话，先找出来
                    .filter(e -> e.getSimilarity() > 0.989).collect(Collectors.toList());
            List<Text2SQLExemplar> noSame = shuffledList.stream()
                    .filter(e -> e.getSimilarity() <= 0.989).collect(Collectors.toList());
            if ((noSame.size() - same.size()) > fewShotNumber) {// 去除部分最低分
                noSame.sort(Comparator.comparingDouble(Text2SQLExemplar::getSimilarity));
                noSame = noSame.subList((noSame.size() - fewShotNumber) / 2, noSame.size());
            }
            Text2SQLExemplar mostSimilar = noSame.get(noSame.size() - 1);
            Collections.shuffle(noSame);
            List<Text2SQLExemplar> ts;
            if (same.size() > 0) {// 一样的话，必须作为提示语
                ts = new ArrayList<>();
                int needSize = Math.min(noSame.size() + same.size(), fewShotNumber);
                if (needSize > same.size()) {
                    ts.addAll(noSame.subList(0, needSize - same.size()));
                }
                ts.addAll(same);
            } else { // 至少要一个最像的
                ts = noSame.subList(0, Math.min(noSame.size(), fewShotNumber));
                if (!ts.contains(mostSimilar)) {
                    ts.remove(ts.size() - 1);
                    ts.add(mostSimilar);
                }
            }
            results.add(ts);
        }
        return results;
    }
*/


    public List<List<Text2SQLExemplar>> getFewShotExemplars(LLMReq llmReq) {
        int exemplarRecallNumber = parseIntConfig(PARSER_EXEMPLAR_RECALL_NUMBER, 10, 0);
        int fewShotNumber = parseIntConfig(PARSER_FEW_SHOT_NUMBER, 3, 0);
        int selfConsistencyNumber = resolveSelfConsistencyNumber(llmReq);

        String targetDataset = llmReq.getSchema() != null ? llmReq.getSchema().getDataSetName() : null;
        List<Text2SQLExemplar> exemplars = Lists.newArrayList();
        if (!CollectionUtils.isEmpty(llmReq.getDynamicExemplars())) {
            if (StringUtils.isNotBlank(targetDataset)) {
                List<Text2SQLExemplar> sameDynamic = llmReq.getDynamicExemplars().stream()
                        .filter(e -> (e.getDbSchema() != null && e.getDbSchema().contains(targetDataset))
                                || (e.getSql() != null && e.getSql().contains(targetDataset)))
                        .collect(Collectors.toList());
                exemplars.addAll(sameDynamic);
            } else {
                exemplars.addAll(llmReq.getDynamicExemplars());
            }
        }

        int recallSize = exemplarRecallNumber - exemplars.size();
        if (recallSize > 0) {
            List<Text2SQLExemplar> recalled = exemplarService.recallExemplars(llmReq.getQueryText(), recallSize);
            // 过滤掉相似度过低的示例（阈值 0.7，可调整）
            recalled.removeIf(e -> e.getSimilarity() < 0.7);
            if (StringUtils.isNotBlank(targetDataset)) {
                List<Text2SQLExemplar> sameDataset = recalled.stream()
                        .filter(e -> (e.getDbSchema() != null && e.getDbSchema().contains(targetDataset))
                                || (e.getSql() != null && e.getSql().contains(targetDataset)))
                        .collect(Collectors.toList());
                int take = Math.min(sameDataset.size(), recallSize);
                exemplars.addAll(sameDataset.subList(0, take));
            } else {
                exemplars.addAll(recalled);
            }
        }

        List<List<Text2SQLExemplar>> results = new ArrayList<>();
        if (CollectionUtils.isEmpty(exemplars) || fewShotNumber == 0) {
            for (int i = 0; i < selfConsistencyNumber; i++) {
                results.add(Collections.emptyList());
            }
            return results;
        }

        // use random collection of exemplars for each self-consistency inference
        for (int i = 0; i < selfConsistencyNumber; i++) {
            List<Text2SQLExemplar> shuffledList = new ArrayList<>(exemplars);
            List<Text2SQLExemplar> same = shuffledList.stream() // 相似度极高的话，先找出来
                    .filter(e -> e.getSimilarity() > 0.989).collect(Collectors.toList());
            List<Text2SQLExemplar> noSame = shuffledList.stream()
                    .filter(e -> e.getSimilarity() <= 0.989).collect(Collectors.toList());
            if ((noSame.size() - same.size()) > fewShotNumber) {// 去除部分最低分
                noSame.sort(Comparator.comparingDouble(Text2SQLExemplar::getSimilarity));
                noSame = new ArrayList<>(
                        noSame.subList((noSame.size() - fewShotNumber) / 2, noSame.size()));
            }
            Text2SQLExemplar mostSimilar = noSame.stream()
                    .max(Comparator.comparingDouble(Text2SQLExemplar::getSimilarity)).orElse(null);
            Collections.shuffle(noSame);
            List<Text2SQLExemplar> ts;
            if (same.size() > 0) {// 一样的话，必须作为提示语
                ts = new ArrayList<>();
                int needSize = Math.min(noSame.size() + same.size(), fewShotNumber);
                if (needSize > same.size()) {
                    ts.addAll(noSame.subList(0, needSize - same.size()));
                }
                ts.addAll(same);
            } else if (!noSame.isEmpty()) { // 至少要一个最像的
                ts = new ArrayList<>(noSame.subList(0, Math.min(noSame.size(), fewShotNumber)));
                if (mostSimilar != null && !ts.contains(mostSimilar) && !ts.isEmpty()) {
                    ts.remove(ts.size() - 1);
                    ts.add(mostSimilar);
                }
            } else {
                ts = new ArrayList<>();
            }
            results.add(ts);
        }
        return results;
    }

    private int resolveSelfConsistencyNumber(LLMReq llmReq) {
        if (llmReq != null && llmReq.getChatAppConfig() != null) {
            ChatApp s2SqlApp = llmReq.getChatAppConfig().get(OnePassSCSqlGenStrategy.APP_KEY);
            if (s2SqlApp != null && s2SqlApp.getSelfConsistencyNumber() != null
                    && s2SqlApp.getSelfConsistencyNumber() >= 1) {
                return s2SqlApp.getSelfConsistencyNumber();
            }
        }
        return parseIntConfig(PARSER_SELF_CONSISTENCY_NUMBER, 1, 1);
    }

    private int parseIntConfig(com.tencent.supersonic.common.pojo.Parameter parameter,
            int defaultValue, int minValue) {
        String raw = parserConfig.getParameterValue(parameter);
        if (StringUtils.isBlank(raw)) {
            return Math.max(minValue, defaultValue);
        }
        try {
            return Math.max(minValue, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return Math.max(minValue, defaultValue);
        }
    }

    public String buildSideInformation(LLMReq llmReq) {
        String currentDate = llmReq.getCurrentDate();
        List<String> sideInfos = Lists.newArrayList();
        sideInfos.add(String.format("CurrentDate=[%s]", currentDate));

        if (StringUtils.isNotBlank(llmReq.getLatestDataTime())) {
            sideInfos.add(String.format("LatestDataTime=[%s]", llmReq.getLatestDataTime().trim()));
        }

        if (StringUtils.isNotEmpty(llmReq.getPriorExts())) {
            sideInfos.add(String.format("PriorKnowledge=[%s]", llmReq.getPriorExts()));
        }

        LLMReq.LLMSchema schema = llmReq.getSchema();
        if (!isSupportWith(schema.getDatabaseType(), schema.getDatabaseVersion())) {
            sideInfos.add("[Database does not support with statement]");
        }

        String termStr = buildTermStr(llmReq);
        if (StringUtils.isNotEmpty(termStr)) {
            sideInfos.add(String.format("DomainTerms=[%s]", termStr));
        }

        return String.join(",", sideInfos);
    }

    public String buildSchemaStr(LLMReq llmReq) {
        String tableStr = llmReq.getSchema().getDataSetName();

        List<String> metrics = Lists.newArrayList();
        deduplicateSchemaElements(llmReq.getSchema().getMetrics()).forEach(metric -> {
            StringBuilder metricStr = new StringBuilder();
            metricStr.append("<");
            metricStr.append(metric.getName());
            if (!CollectionUtils.isEmpty(metric.getAlias())) {
                String alias = String.join(",", metric.getAlias());
                metricStr.append(" ALIAS '").append(alias).append("'");
            }
            if (StringUtils.isNotEmpty(metric.getDataFormatType())) {
                String dataFormatType = metric.getDataFormatType();
                if (DataFormatTypeEnum.DECIMAL.getName().equalsIgnoreCase(dataFormatType)
                        || DataFormatTypeEnum.PERCENT.getName().equalsIgnoreCase(dataFormatType)) {
                    metricStr.append(" FORMAT '").append(dataFormatType).append("'");
                }
            }
            if (StringUtils.isNotEmpty(metric.getDescription())) {
                metricStr.append(" COMMENT '").append(metric.getDescription()).append("'");
            }
            if (StringUtils.isNotEmpty(metric.getDefaultAgg())) {
                metricStr.append(" AGGREGATE '").append(metric.getDefaultAgg().toUpperCase())
                        .append("'");
            }
            metricStr.append(">");
            metrics.add(metricStr.toString());
        });

        List<String> dimensions = Lists.newArrayList();
        deduplicateSchemaElements(llmReq.getSchema().getDimensions()).forEach(dimension -> {
            StringBuilder dimensionStr = new StringBuilder();
            dimensionStr.append("<");
            dimensionStr.append(dimension.getName());
            if (!CollectionUtils.isEmpty(dimension.getAlias())) {
                String alias = String.join(";", dimension.getAlias());
                dimensionStr.append(" ALIAS '").append(alias).append("'");
            }
            if (dimension.getExtInfo() != null
                    && Objects.nonNull(dimension.getExtInfo().get(DIMENSION_DATA_TYPE))) {
                dimensionStr.append(" DATATYPE '")
                        .append(dimension.getExtInfo().get(DIMENSION_DATA_TYPE)).append("'");
            }
            if (StringUtils.isNotEmpty(dimension.getTimeFormat())) {
                dimensionStr.append(" FORMAT '").append(dimension.getTimeFormat()).append("'");
            }
            if (StringUtils.isNotEmpty(dimension.getDescription())) {
                dimensionStr.append(" COMMENT '").append(dimension.getDescription()).append("'");
            }
            dimensionStr.append(">");
            dimensions.add(dimensionStr.toString());
        });

        List<String> values = Lists.newArrayList();
        List<LLMReq.ElementValue> elementValueList = llmReq.getSchema().getValues();
        if (elementValueList != null) {
            elementValueList.forEach(value -> {
                StringBuilder valueStr = new StringBuilder();
                String fieldName = value.getFieldName();
                String fieldValue = value.getFieldValue();
                valueStr.append(String.format("<%s='%s'>", fieldName, fieldValue));
                values.add(valueStr.toString());
            });
        }

        String partitionTimeStr = "";
        if (llmReq.getSchema().getPartitionTime() != null) {
            partitionTimeStr =
                    String.format("%s FORMAT '%s'", llmReq.getSchema().getPartitionTime().getName(),
                            llmReq.getSchema().getPartitionTime().getTimeFormat());
        }

        String primaryKeyStr = "";
        if (llmReq.getSchema().getPrimaryKey() != null) {
            primaryKeyStr = String.format("%s", llmReq.getSchema().getPrimaryKey().getName());
        }

        String databaseTypeStr = "";
        if (llmReq.getSchema().getDatabaseType() != null) {
            databaseTypeStr = llmReq.getSchema().getDatabaseType();
        }
        String databaseVersionStr = "";
        if (llmReq.getSchema().getDatabaseVersion() != null) {
            databaseVersionStr = llmReq.getSchema().getDatabaseVersion();
        }

        String tableDescPart = StringUtils.isNotBlank(llmReq.getSchema().getDataSetDescription())
                ? String.format(", TableDescription=[%s]",
                        llmReq.getSchema().getDataSetDescription().trim())
                : "";

        String template =
                "DatabaseType=[%s], DatabaseVersion=[%s], Table=[%s]%s, PartitionTimeField=[%s], PrimaryKeyField=[%s], "
                        + "Metrics=[%s], Dimensions=[%s], Values=[%s]";
        return String.format(template, databaseTypeStr, databaseVersionStr, tableStr, tableDescPart,
                partitionTimeStr, primaryKeyStr, String.join(",", metrics),
                String.join(",", dimensions), String.join(",", values));
    }

    private static List<SchemaElement> deduplicateSchemaElements(List<SchemaElement> elements) {
        if (CollectionUtils.isEmpty(elements)) {
            return Collections.emptyList();
        }
        Map<String, SchemaElement> merged = new LinkedHashMap<>();
        for (SchemaElement element : elements) {
            if (element == null || StringUtils.isBlank(element.getName())) {
                continue;
            }
            String key = element.getName() + "::" + StringUtils.defaultString(element.getBizName());
            SchemaElement existing = merged.get(key);
            if (existing == null) {
                Map<String, Object> extCopy = element.getExtInfo() == null
                        ? new HashMap<>() : new HashMap<>(element.getExtInfo());
                SchemaElement copy = SchemaElement.builder()
                        .name(element.getName())
                        .bizName(element.getBizName())
                        .alias(CollectionUtils.isEmpty(element.getAlias())
                                ? null : new ArrayList<>(new LinkedHashSet<>(element.getAlias())))
                        .dataFormatType(element.getDataFormatType())
                        .description(element.getDescription())
                        .defaultAgg(element.getDefaultAgg())
                        .extInfo(extCopy)
                        .build();
                merged.put(key, copy);
            } else {
                if (!CollectionUtils.isEmpty(element.getAlias())) {
                    LinkedHashSet<String> aliases = new LinkedHashSet<>();
                    if (!CollectionUtils.isEmpty(existing.getAlias())) {
                        aliases.addAll(existing.getAlias());
                    }
                    aliases.addAll(element.getAlias());
                    existing.setAlias(new ArrayList<>(aliases));
                }
                if (StringUtils.isBlank(existing.getDescription())
                        && StringUtils.isNotBlank(element.getDescription())) {
                    existing.setDescription(element.getDescription());
                }
                if (StringUtils.isBlank(existing.getDataFormatType())
                        && StringUtils.isNotBlank(element.getDataFormatType())) {
                    existing.setDataFormatType(element.getDataFormatType());
                }
                if (StringUtils.isBlank(existing.getDefaultAgg())
                        && StringUtils.isNotBlank(element.getDefaultAgg())) {
                    existing.setDefaultAgg(element.getDefaultAgg());
                }
                if (element.getExtInfo() != null && !element.getExtInfo().isEmpty()) {
                    element.getExtInfo().forEach((k, v) -> {
                        if (v != null && existing.getExtInfo().get(k) == null) {
                            existing.getExtInfo().put(k, v);
                        }
                    });
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    private String buildTermStr(LLMReq llmReq) {
        List<LLMReq.Term> terms = llmReq.getTerms();
        List<String> termStr = Lists.newArrayList();
        terms.forEach(term -> {
            StringBuilder termsDesc = new StringBuilder();
            String description = term.getDescription();
            termsDesc.append(String.format("<%s COMMENT '%s'>", term.getName(), description));
            termStr.add(termsDesc.toString());
        });
        String ret = "";
        if (!termStr.isEmpty()) {
            ret = String.join(",", termStr);
        }

        return ret;
    }

    public static boolean isSupportWith(String type, String version) {
        if (type.equalsIgnoreCase(EngineType.MYSQL.getName()) && Objects.nonNull(version)
                && StringUtil.compareVersion(version, "8.0") < 0) {
            return false;
        }
        if (type.equalsIgnoreCase(EngineType.CLICKHOUSE.getName()) && Objects.nonNull(version)
                && StringUtil.compareVersion(version, "20.4") < 0) {
            return false;
        }
        return true;
    }
}

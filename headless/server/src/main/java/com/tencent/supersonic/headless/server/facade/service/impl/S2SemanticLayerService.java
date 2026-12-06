package com.tencent.supersonic.headless.server.facade.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.AuthType;
import com.tencent.supersonic.common.pojo.enums.TaskStatusEnum;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.enums.SemanticType;
import com.tencent.supersonic.headless.api.pojo.request.*;
import com.tencent.supersonic.headless.api.pojo.response.*;
import com.tencent.supersonic.headless.chat.knowledge.HanlpMapResult;
import com.tencent.supersonic.headless.chat.knowledge.KnowledgeBaseService;
import com.tencent.supersonic.headless.chat.knowledge.MapResult;
import com.tencent.supersonic.headless.chat.knowledge.SearchService;
import com.tencent.supersonic.headless.chat.knowledge.helper.HanlpHelper;
import com.tencent.supersonic.headless.chat.knowledge.helper.NatureHelper;
import com.tencent.supersonic.headless.chat.utils.UnitCompletionHelper;
import com.tencent.supersonic.headless.core.cache.QueryCache;
import com.tencent.supersonic.headless.core.executor.QueryExecutor;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.pojo.SqlQuery;
import com.tencent.supersonic.headless.core.pojo.StructQuery;
import com.tencent.supersonic.headless.core.translator.SemanticTranslator;
import com.tencent.supersonic.headless.core.translator.TranslatorConfig;
import com.tencent.supersonic.headless.core.utils.ComponentFactory;
import com.tencent.supersonic.headless.server.annotation.S2DataPermission;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import com.tencent.supersonic.headless.server.manager.SemanticSchemaManager;
import com.tencent.supersonic.headless.server.service.*;
import com.tencent.supersonic.headless.server.utils.*;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Slf4j
public class S2SemanticLayerService implements SemanticLayerService {

    private final StatUtils statUtils;
    private final QueryUtils queryUtils;
    private final SemanticSchemaManager semanticSchemaManager;
    private final DataSetService dataSetService;
    private final SchemaService schemaService;
    private final SemanticTranslator semanticTranslator;
    private final MetricDrillDownChecker metricDrillDownChecker;
    private final KnowledgeBaseService knowledgeBaseService;
    private final MetricService metricService;
    private final DomainService domainService;
    private final DimensionService dimensionService;
    private final TranslatorConfig translatorConfig;
    private final QueryCache queryCache = ComponentFactory.getQueryCache();
    private final List<QueryExecutor> queryExecutors = ComponentFactory.getQueryExecutors();

    private final HybridSqlParserService hybridSqlParserService;

    public S2SemanticLayerService(StatUtils statUtils, QueryUtils queryUtils,
                                  SemanticSchemaManager semanticSchemaManager, DataSetService dataSetService,
                                  SchemaService schemaService, SemanticTranslator semanticTranslator,
                                  MetricDrillDownChecker metricDrillDownChecker,
                                  KnowledgeBaseService knowledgeBaseService, MetricService metricService,
                                  DimensionService dimensionService, DomainService domainService,
                                  TranslatorConfig translatorConfig, HybridSqlParserService hybridSqlParserService) {
        this.statUtils = statUtils;
        this.queryUtils = queryUtils;
        this.semanticSchemaManager = semanticSchemaManager;
        this.dataSetService = dataSetService;
        this.schemaService = schemaService;
        this.semanticTranslator = semanticTranslator;
        this.metricDrillDownChecker = metricDrillDownChecker;
        this.knowledgeBaseService = knowledgeBaseService;
        this.metricService = metricService;
        this.dimensionService = dimensionService;
        this.domainService = domainService;
        this.translatorConfig = translatorConfig;
        this.hybridSqlParserService = hybridSqlParserService;
    }

    @Override
    public DataSetSchema getDataSetSchema(Long id) {
        return schemaService.getDataSetSchema(id);
    }

    @Override
    public SemanticSchema getSemanticSchema(Set<Long> dataSetIds) {
        return schemaService.getSemanticSchema(dataSetIds);
    }

    @S2DataPermission
    @Override
    public SemanticTranslateResp translate(SemanticQueryReq queryReq, User user) throws Exception {
        QueryStatement queryStatement = buildQueryStatement(queryReq, user);
        semanticTranslator.translate(queryStatement);
        return SemanticTranslateResp.builder().querySQL(queryStatement.getSql())
                .isOk(queryStatement.isOk()).errMsg(queryStatement.getErrMsg()).build();
    }

    @Override
    @S2DataPermission
    @SneakyThrows
    public SemanticQueryResp queryByReq(SemanticQueryReq queryReq, User user) {
        TaskStatusEnum state = TaskStatusEnum.SUCCESS;
        log.info("[queryReq:{}]", queryReq);
        try {
            // 1.initStatInfo
            statUtils.initStatInfo(queryReq, user);

            // 2.query from cache
            String cacheKey = queryCache.getCacheKey(queryReq);
            Object query = PipelineTrace.span("EXECUTING", "QueryCacheLookup", "CACHE", () -> {
                Object cached = queryCache.query(queryReq, cacheKey);
                PipelineTrace.attr("cacheHit", cached != null);
                PipelineTrace.summary(cached != null ? "命中查询缓存" : "未命中缓存");
                return cached;
            });
            if (Objects.nonNull(query)) {
                log.info("cacheKey:{},query:{}", cacheKey,
                        StringUtils.normalizeSpace(query.toString()));
            }
            if (Objects.nonNull(query)) {
                SemanticQueryResp queryResp = (SemanticQueryResp) query;
                queryResp.setUseCache(true);
                return queryResp;
            }
            StatUtils.get().setUseResultCache(false);

            // 3 translate query
            QueryStatement queryStatement = buildQueryStatement(queryReq, user);
            if (!queryStatement.isTranslated()) {
                semanticTranslator.translate(queryStatement);
            }

            // Check whether the dimensions of the metric drill-down are correct temporarily,
            // add the abstraction of a validator later.
            metricDrillDownChecker.checkQuery(queryStatement);

            // 4.execute query
            SemanticQueryResp queryResp = null;
            for (QueryExecutor queryExecutor : queryExecutors) {
                SemanticQueryResp execResp = PipelineTrace.callSpi("EXECUTING", queryExecutor,
                        () -> queryExecutor.accept(queryStatement), () -> {
                            SemanticQueryResp resp = queryExecutor.execute(queryStatement);
                            queryUtils.populateQueryColumns(resp, queryStatement.getSemanticSchema());
                            int rows = resp != null && resp.getResultList() != null
                                    ? resp.getResultList().size() : 0;
                            PipelineTrace.attr("rowCount", rows);
                            PipelineTrace.sql("实际执行 SQL", queryStatement.getSql());
                            PipelineTrace.summary("返回 " + rows + " 行");
                            if (resp != null && StringUtils.isNotBlank(resp.getErrorMsg())) {
                                PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                            }
                            return resp;
                        });
                if (execResp != null) {
                    queryResp = execResp;
                }
            }

            // 4.5 从sql中获取字段名称和queryStatement中的semanticSchema的metrics做对比获取指标单位（需在写入缓存前完成）
            if (Objects.nonNull(queryResp) && StringUtils.isNotEmpty(queryStatement.getSql())) {
                List<SqlFieldMapping> sqlFieldMappings =
                        hybridSqlParserService.parseSql(queryStatement.getSql());
                List<MetricSchemaResp> metricSchemaResps =
                        queryStatement.getSemanticSchema().getMetrics();
                log.info("解析SQl字段和别名对应：{}", sqlFieldMappings);
                if (sqlFieldMappings != null && metricSchemaResps != null) {
                    List<QueryColumn> metricColumns = queryResp.getMetricColumns();
                    if (metricColumns != null && !metricColumns.isEmpty()) {
                        for (QueryColumn queryColumn : metricColumns) {
                            String name = queryColumn.getName();
                            Optional<SqlFieldMapping> sqlFieldMappingOptional =
                                    sqlFieldMappings.stream()
                                            .filter(e -> e.getAlias() != null
                                                    && e.getAlias().equals(name))
                                            .findFirst();
                            if (sqlFieldMappingOptional.isPresent()) {
                                SqlFieldMapping sqlFieldMapping = sqlFieldMappingOptional.get();
                                Optional<MetricSchemaResp> metricSchemaRespOptional =
                                        metricSchemaResps.stream()
                                                .filter(e -> e.getBizName()
                                                        .equals(sqlFieldMapping.getField()))
                                                .findFirst();
                                if (metricSchemaRespOptional.isPresent()) {
                                    MetricSchemaResp metricSchemaResp =
                                            metricSchemaRespOptional.get();
                                    queryColumn.setUnit(metricSchemaResp.getUnit());
                                }
                            }
                        }
                    }
                }
            }

            // 5.reset cache and set stateInfo
            Boolean setCacheSuccess = queryCache.put(cacheKey, queryResp);
            if (setCacheSuccess) {
                // if result is not null, update cache data
                statUtils.updateResultCacheKey(cacheKey);
            }
            if (Objects.isNull(queryResp)) {
                state = TaskStatusEnum.ERROR;
            } else {
                queryResp.appendErrorMsg(queryStatement.getErrMsg());
            }

            return queryResp;
        } catch (Exception e) {
            log.error("exception in queryByReq:{}, e: ", queryReq, e);
            state = TaskStatusEnum.ERROR;
            throw e;
        } finally {
            statUtils.statInfo2DbAsync(state);
        }
    }

    @Override
    public SemanticQueryResp queryDimensionValue(DimensionValueReq dimensionValueReq, User user) {
        SemanticQueryResp semanticQueryResp = new SemanticQueryResp();
        DimensionResp dimensionResp = getDimension(dimensionValueReq);
        Set<Long> dataSetIds = dimensionValueReq.getDataSetIds();
        dimensionValueReq.setModelId(dimensionResp.getModelId());

        List<String> dimensionValues = getDimensionValuesFromDict(dimensionValueReq, dataSetIds);

        // try to query dimensionValue from the database.
        if (CollectionUtils.isEmpty(dimensionValues)) {
            return getDimensionValuesFromDb(dimensionValueReq, user);
        }

        List<QueryColumn> columns = createQueryColumns(dimensionValueReq);
        List<Map<String, Object>> resultList = createResultList(dimensionValueReq, dimensionValues);

        semanticQueryResp.setColumns(columns);
        semanticQueryResp.setResultList(resultList);
        return semanticQueryResp;
    }

    private List<String> getDimensionValuesFromDict(DimensionValueReq dimensionValueReq,
            Set<Long> dataSetIds) {
        if (StringUtils.isBlank(dimensionValueReq.getValue())) {
            return SearchService.getDimensionValue(dimensionValueReq);
        }

        Map<Long, List<Long>> modelIdToDataSetIds = new HashMap<>();
        modelIdToDataSetIds.put(dimensionValueReq.getModelId(), new ArrayList<>(dataSetIds));

        List<HanlpMapResult> hanlpMapResultList = knowledgeBaseService
                .prefixSearch(dimensionValueReq.getValue(), 2000, modelIdToDataSetIds, dataSetIds);

        HanlpHelper.transLetterOriginal(hanlpMapResultList);

        return hanlpMapResultList.stream()
                .filter(o -> o.getNatures().stream().map(NatureHelper::getElementID)
                        .anyMatch(elementID -> dimensionValueReq.getElementID().equals(elementID)))
                .map(MapResult::getName).collect(Collectors.toList());
    }

    private SemanticQueryResp getDimensionValuesFromDb(DimensionValueReq queryDimValueReq,
            User user) {
        QuerySqlReq querySqlReq = new QuerySqlReq();
        List<ModelResp> modelResps =
                schemaService.getModelList(Lists.newArrayList(queryDimValueReq.getModelId()));
        DimensionResp dimensionResp = schemaService.getDimension(queryDimValueReq.getBizName(),
                queryDimValueReq.getModelId());
        ModelResp modelResp = modelResps.get(0);
        String sql = String.format("select distinct %s from %s where 1=1", dimensionResp.getName(),
                modelResp.getName());
        List<Dimension> timeDims = modelResp.getTimeDimension();
        if (CollectionUtils.isNotEmpty(timeDims)) {
            sql = String.format("%s and %s >= '%s' and %s <= '%s'", sql,
                    queryDimValueReq.getDateInfo().getDateField(),
                    queryDimValueReq.getDateInfo().getStartDate(),
                    queryDimValueReq.getDateInfo().getDateField(),
                    queryDimValueReq.getDateInfo().getEndDate());
        }
        if (StringUtils.isNotBlank(queryDimValueReq.getValue())) {
            sql += " AND " + queryDimValueReq.getBizName() + " LIKE '%"
                    + queryDimValueReq.getValue() + "%'";
        }
        querySqlReq.setModelIds(Sets.newHashSet(queryDimValueReq.getModelId()));
        querySqlReq.setSql(sql);

        return queryByReq(querySqlReq, user);
    }

    private List<QueryColumn> createQueryColumns(DimensionValueReq dimensionValueReq) {
        QueryColumn queryColumn = new QueryColumn();
        queryColumn.setBizName(dimensionValueReq.getBizName());
        queryColumn.setShowType(SemanticType.CATEGORY.name());
        queryColumn.setAuthorized(true);
        queryColumn.setType("CHAR");

        List<QueryColumn> columns = new ArrayList<>();
        columns.add(queryColumn);
        return columns;
    }

    private List<Map<String, Object>> createResultList(DimensionValueReq dimensionValueReq,
            List<String> dimensionValues) {
        return dimensionValues.stream().map(value -> {
            Map<String, Object> map = new HashMap<>();
            map.put(dimensionValueReq.getBizName(), value);
            return map;
        }).collect(Collectors.toList());
    }

    private DimensionResp getDimension(DimensionValueReq dimensionValueReq) {
        Long elementID = dimensionValueReq.getElementID();
        DimensionResp dimensionResp = schemaService.getDimension(elementID);
        if (dimensionResp == null) {
            String bizName = dimensionValueReq.getBizName();
            Long modelId = dimensionValueReq.getModelId();
            return schemaService.getDimension(bizName, modelId);
        }
        return dimensionResp;
    }

    @Override
    public List<ItemResp> getDomainDataSetTree(User user) {
        List<Long> domainsWithAuth = domainService.getDomainAuthSet(user, AuthType.VIEWER).stream()
                .map(DomainResp::getId).toList();
        return schemaService.getDomainDataSetTree().stream()
                .filter(item -> domainsWithAuth.contains(item.getId())).toList();
    }

    @Override
    public List<DimensionResp> getDimensions(MetaFilter metaFilter) {
        return dimensionService.getDimensions(metaFilter);
    }

    @Override
    public List<MetricResp> getMetrics(MetaFilter metaFilter) {
        return metricService.getMetrics(metaFilter);
    }

    private QueryStatement buildQueryStatement(SemanticQueryReq semanticQueryReq, User user) {
        QueryStatement queryStatement = null;
        if (semanticQueryReq instanceof QuerySqlReq) {
            queryStatement = buildSqlQueryStatement((QuerySqlReq) semanticQueryReq, user);
        }
        if (semanticQueryReq instanceof QueryStructReq) {
            queryStatement = buildStructQueryStatement(semanticQueryReq);
        }
        if (semanticQueryReq instanceof QueryMultiStructReq) {
            queryStatement = buildMultiStructQueryStatement((QueryMultiStructReq) semanticQueryReq);
        }
        if (Objects.nonNull(queryStatement) && Objects.nonNull(semanticQueryReq.getSqlInfo())
                && StringUtils.isNotBlank(semanticQueryReq.getSqlInfo().getQuerySQL())) {
            queryStatement.setSql(semanticQueryReq.getSqlInfo().getQuerySQL());
            queryStatement.setIsTranslated(true);
        }
        if (queryStatement != null) {
            queryStatement.setUser(user);
        }
        return queryStatement;
    }

    private QueryStatement buildQueryStatement(SemanticQueryReq queryReq) {
        SchemaFilterReq schemaFilterReq = new SchemaFilterReq();
        schemaFilterReq.setDataSetId(queryReq.getDataSetId());
        schemaFilterReq.setModelIds(queryReq.getModelIds());
        SemanticSchemaResp semanticSchemaResp = schemaService.fetchSemanticSchema(schemaFilterReq);

        QueryStatement queryStatement = new QueryStatement();
        queryStatement.setEnableOptimize(queryUtils.enableOptimize());
        if (!queryReq.getIsLimit()) {
            queryStatement.setLimit(100000);
            if (queryReq.getSqlInfo() != null && StringUtils.isNotEmpty(queryReq.getSqlInfo().getQuerySQL())) {
                String newQuerySql = modifyLimit(queryReq.getSqlInfo().getQuerySQL(), queryStatement.getLimit());
                queryReq.getSqlInfo().setQuerySQL(newQuerySql);
            }
        } else {
            queryStatement.setLimit(Integer.parseInt(
                    translatorConfig.getParameterValue(TranslatorConfig.TRANSLATOR_RESULT_LIMIT)));
        }
        queryStatement.setDataSetId(queryReq.getDataSetId());
        queryStatement.setDataSetName(queryReq.getDataSetName());
        queryStatement.setSemanticSchema(semanticSchemaResp);
        queryStatement.setOntology(semanticSchemaManager.buildOntology(semanticSchemaResp));
        return queryStatement;
    }
    public  String modifyLimit(String sql, int newLimit) {
        Pattern LIMIT_PATTERN = Pattern.compile("(?i)\\bLIMIT\\s+(\\d+)(?:\\s*,\\s*(\\d+))?\\b");
        Matcher m = LIMIT_PATTERN.matcher(sql);
        if (m.find()) {
            if (m.group(2) != null) {
                // 格式：LIMIT offset, count → 保持offset不变，只改count
                String offset = m.group(1);
                return sql.replaceFirst("(?i)\\bLIMIT\\s+\\d+\\s*,\\s*\\d+\\b", "LIMIT " + offset + ", " + newLimit);
            } else {
                // 格式：LIMIT N → 直接改N
                return sql.replaceFirst("(?i)\\bLIMIT\\s+\\d+\\b", "LIMIT " + newLimit);
            }
        }
        // 如果没有LIMIT，追加一个
        return sql + " LIMIT " + newLimit;
    }

    private QueryStatement buildSqlQueryStatement(QuerySqlReq querySqlReq, User user) {
        if (StringUtils.isNotBlank(querySqlReq.getSql())) {
            try {
                String tableName = SqlSelectHelper.getTableName(querySqlReq.getSql());
                if (StringUtils.isNotBlank(tableName)) {
                    Long sqlDataSetId = dataSetService.getDataSetIdFromSql(querySqlReq.getSql(), user);
                    if (sqlDataSetId != null && !sqlDataSetId.equals(querySqlReq.getDataSetId())) {
                        log.info("buildSqlQueryStatement dataset id mismatch: req={}, sqlDataSetId={}",
                                querySqlReq.getDataSetId(), sqlDataSetId);
                        querySqlReq.setDataSetId(sqlDataSetId);
                        DataSetResp dataSetResp = dataSetService.getDataSet(sqlDataSetId);
                        if (dataSetResp != null) {
                            querySqlReq.setDataSetName(dataSetResp.getName());
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("getDataSetIdFromSql failed: {}", e.getMessage());
            }
        }
        if (querySqlReq.needGetDataSetId()) {
            Long dataSetId = dataSetService.getDataSetIdFromSql(querySqlReq.getSql(), user);
            querySqlReq.setDataSetId(dataSetId);
        }
        if (querySqlReq.getDataSetId() != null && StringUtils.isEmpty(querySqlReq.getDataSetName())) {
            DataSetResp dataSetResp = dataSetService.getDataSet(querySqlReq.getDataSetId());
            if (dataSetResp != null) {
                querySqlReq.setDataSetName(dataSetResp.getName());
            }
        }

        QueryStatement queryStatement = buildQueryStatement(querySqlReq);
        queryStatement.setIsS2SQL(true);

        SqlQuery sqlQuery = new SqlQuery();
        sqlQuery.setSql(querySqlReq.getSql());
        queryStatement.setSqlQuery(sqlQuery);

        if (querySqlReq.getDataSetId() != null) {
            DataSetResp dataSetResp = dataSetService.getDataSet(querySqlReq.getDataSetId());
            if (dataSetResp != null) {
                queryStatement.setDataSetId(dataSetResp.getId());
                queryStatement.setDataSetName(dataSetResp.getName());
                sqlQuery.setTable(Constants.TABLE_PREFIX + dataSetResp.getId());
            }
        }
        return queryStatement;
    }

    private QueryStatement buildStructQueryStatement(SemanticQueryReq queryReq) {
        QueryStatement queryStatement = buildQueryStatement(queryReq);
        StructQuery structQuery = new StructQuery();
        BeanUtils.copyProperties(queryReq, structQuery);
        queryStatement.setStructQuery(structQuery);
        queryStatement.setIsS2SQL(false);
        return queryStatement;
    }

    private QueryStatement buildMultiStructQueryStatement(QueryMultiStructReq queryMultiStructReq) {
        List<QueryStatement> queryStatements = new ArrayList<>();
        for (QueryStructReq queryStructReq : queryMultiStructReq.getQueryStructReqs()) {
            QueryStatement queryStatement = buildStructQueryStatement(queryStructReq);
            try {
                semanticTranslator.translate(queryStatement);
            } catch (Exception e) {
                log.warn("Failed to translate for semantic query " + queryStructReq);
            }
            queryStatements.add(queryStatement);
        }
        log.info("Union multiple query statements:{}", queryStatements);
        return queryUtils.unionAll(queryMultiStructReq, queryStatements);
    }

}

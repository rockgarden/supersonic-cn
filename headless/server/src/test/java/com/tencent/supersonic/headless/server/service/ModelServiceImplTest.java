package com.tencent.supersonic.headless.server.service;

import com.google.common.collect.Lists;
import com.tencent.supersonic.auth.api.authentication.service.UserService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.AggOperatorEnum;
import com.tencent.supersonic.common.pojo.enums.StatusEnum;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.DimensionTimeTypeParams;
import com.tencent.supersonic.headless.api.pojo.FieldParam;
import com.tencent.supersonic.headless.api.pojo.Identify;
import com.tencent.supersonic.headless.api.pojo.Measure;
import com.tencent.supersonic.headless.api.pojo.MetricDefineByFieldParams;
import com.tencent.supersonic.headless.api.pojo.MetricDefineByMeasureParams;
import com.tencent.supersonic.headless.api.pojo.ModelDetail;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.enums.IdentifyType;
import com.tencent.supersonic.headless.api.pojo.enums.MetricDefineType;
import com.tencent.supersonic.headless.api.pojo.request.MetricReq;
import com.tencent.supersonic.headless.api.pojo.request.ModelDescReq;
import com.tencent.supersonic.headless.api.pojo.request.ModelReq;
import com.tencent.supersonic.headless.api.pojo.response.DimensionResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.server.persistence.dataobject.ModelDO;
import com.tencent.supersonic.headless.server.persistence.repository.DateInfoRepository;
import com.tencent.supersonic.headless.server.persistence.repository.ModelRepository;
import com.tencent.supersonic.headless.server.service.impl.ModelServiceImpl;
import com.tencent.supersonic.headless.server.utils.AliasGenerateHelper;
import com.tencent.supersonic.headless.server.utils.ModelConverter;
import com.tencent.supersonic.headless.server.utils.ManualCorrectionKeys;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;

class ModelServiceImplTest {

    @Test
    void createModel() throws Exception {
        ModelRepository modelRepository = Mockito.mock(ModelRepository.class);
        ModelService modelService = mockModelService(modelRepository);
        ModelResp actualModelResp = modelService.createModel(mockModelReq(), User.getDefaultUser());
        ModelResp expectedModelResp = buildExpectedModelResp();
        Assertions.assertEquals(expectedModelResp, actualModelResp);
    }

    @Test
    void updateModel() throws Exception {
        ModelRepository modelRepository = Mockito.mock(ModelRepository.class);
        ModelService modelService = mockModelService(modelRepository);
        ModelReq modelReq = mockModelReq_update();
        ModelDO modelDO = ModelConverter.convert(mockModelReq(), User.getDefaultUser());
        when(modelRepository.getModelById(modelReq.getId())).thenReturn(modelDO);
        User user = User.getDefaultUser();
        user.setName("alice");
        ModelResp actualModelResp = modelService.updateModel(modelReq, user);
        ModelResp expectedModelResp = buildExpectedModelResp_update();
        Assertions.assertEquals(expectedModelResp, actualModelResp);
        Assertions.assertEquals("admin", actualModelResp.getCreatedBy());
        Assertions.assertEquals("alice", actualModelResp.getUpdatedBy());
    }

    @Test
    void updateModel_updateAdmin() throws Exception {
        ModelRepository modelRepository = Mockito.mock(ModelRepository.class);
        ModelService modelService = mockModelService(modelRepository);
        ModelReq modelReq = mockModelReq_updateAdmin();
        ModelDO modelDO = ModelConverter.convert(mockModelReq(), User.getDefaultUser());
        when(modelRepository.getModelById(modelReq.getId())).thenReturn(modelDO);
        ModelResp actualModelResp = modelService.updateModel(modelReq, User.getDefaultUser());
        ModelResp expectedModelResp = buildExpectedModelResp();
        Assertions.assertEquals(expectedModelResp, actualModelResp);
    }

    @Test
    void mockModelDescriptionUsesModelFieldsAndPassesMetadataToGenerator() {
        ModelRepository modelRepository = Mockito.mock(ModelRepository.class);
        DimensionService dimensionService = Mockito.mock(DimensionService.class);
        MetricService metricService = Mockito.mock(MetricService.class);
        AliasGenerateHelper aliasGenerateHelper = Mockito.mock(AliasGenerateHelper.class);
        ModelServiceImpl modelService = new ModelServiceImpl(modelRepository,
                Mockito.mock(DatabaseService.class), dimensionService, metricService,
                Mockito.mock(DomainService.class), Mockito.mock(UserService.class),
                Mockito.mock(DataSetService.class), Mockito.mock(DateInfoRepository.class),
                Mockito.mock(ModelRelaService.class),
                Mockito.mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(modelService, "aliasGenerateHelper", aliasGenerateHelper);

        ModelDescReq req = new ModelDescReq();
        req.setModelId(12L);
        req.setName("订单模型");
        req.setBizName("order_model");
        req.setDescription("订单业务数据");
        req.setPrompt("强调订单履约分析");
        DimensionResp dimension = new DimensionResp();
        dimension.setName("下单日期");
        dimension.setBizName("order_date");
        dimension.setDescription("订单创建日期");
        MetricResp metric = new MetricResp();
        metric.setName("订单金额");
        metric.setBizName("order_amount");
        metric.setDescription("订单商品金额合计");

        Mockito.when(dimensionService.getDimensions(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(dimension));
        Mockito.when(metricService.getMetrics(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(metric));
        Mockito.when(aliasGenerateHelper.generateModelDescription(req))
                .thenReturn("订单履约及金额分析");

        String result = modelService.mockModelDescription(req, User.getDefaultUser());

        Assertions.assertEquals("订单履约及金额分析", result);
        Assertions.assertEquals(List.of(dimension), req.getDimensions());
        Assertions.assertEquals(List.of(metric), req.getMetrics());
        MetaFilter expectedFilter = new MetaFilter();
        expectedFilter.setModelIds(Lists.newArrayList(12L));
        Mockito.verify(dimensionService).getDimensions(expectedFilter);
        Mockito.verify(metricService).getMetrics(expectedFilter);
        Mockito.verify(aliasGenerateHelper).generateModelDescription(req);
    }

    @Test
    void mockModelDescriptionRequiresModelId() {
        ModelServiceImpl modelService = new ModelServiceImpl(null, null, null, null, null, null,
                null, null, null, null);

        Assertions.assertThrows(IllegalArgumentException.class,
                () -> modelService.mockModelDescription(new ModelDescReq(), User.getDefaultUser()));
    }

    @Test
    void restoreManuallyCorrectedFieldsKeepsOnlyMarkedValues() {
        DimensionService dimensionService = Mockito.mock(DimensionService.class);
        MetricService metricService = Mockito.mock(MetricService.class);
        ModelServiceImpl modelService = new ModelServiceImpl(null, null, dimensionService,
                metricService, null, null, null, null, null, null);

        Dimension dimension = new Dimension();
        dimension.setBizName("order_date");
        dimension.setDescription("AI dimension description");
        dimension.setAlias("AI date alias");
        Measure measure = new Measure();
        measure.setBizName("order_amount");
        measure.setDescription("AI metric description");
        measure.setAlias("AI amount alias");
        ModelDetail modelDetail = new ModelDetail();
        modelDetail.setDimensions(List.of(dimension));
        modelDetail.setMeasures(List.of(measure));
        ModelReq modelReq = new ModelReq();
        modelReq.setId(12L);
        modelReq.setModelDetail(modelDetail);

        DimensionResp savedDimension = new DimensionResp();
        savedDimension.setBizName("order_date");
        savedDimension.setDescription("Manual dimension description");
        savedDimension.setAlias("Manual date alias");
        savedDimension.setExt(Map.of(ManualCorrectionKeys.DESCRIPTION, true));
        MetricResp savedMetric = new MetricResp();
        savedMetric.setBizName("order_amount");
        savedMetric.setDescription("Manual metric description");
        savedMetric.setAlias("Manual amount alias");
        savedMetric.setExt(Map.of(ManualCorrectionKeys.ALIAS, true));
        Mockito.when(dimensionService.getDimensions(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(savedDimension));
        Mockito.when(metricService.getMetrics(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(savedMetric));

        ReflectionTestUtils.invokeMethod(modelService, "restoreManuallyCorrectedFields", modelReq);

        Assertions.assertEquals("Manual dimension description", dimension.getDescription());
        Assertions.assertEquals("AI date alias", dimension.getAlias());
        Assertions.assertEquals("AI metric description", measure.getDescription());
        Assertions.assertEquals("Manual amount alias", measure.getAlias());
    }

    @Test
    void restoreManuallyCorrectedFieldsFallsBackToStableIdentityWhenBizNameChanges() {
        DimensionService dimensionService = Mockito.mock(DimensionService.class);
        MetricService metricService = Mockito.mock(MetricService.class);
        ModelServiceImpl modelService = new ModelServiceImpl(null, null, dimensionService,
                metricService, null, null, null, null, null, null);

        Dimension dimension = new Dimension();
        dimension.setBizName("renamed_order_date");
        dimension.setExpr("order_date");
        dimension.setName("下单日期");
        dimension.setDescription("AI dimension description");
        dimension.setAlias("AI date alias");
        Measure measure = new Measure();
        measure.setBizName("renamed_order_amount");
        measure.setName("订单金额");
        measure.setDescription("AI metric description");
        measure.setAlias("AI amount alias");
        ModelDetail modelDetail = new ModelDetail();
        modelDetail.setDimensions(List.of(dimension));
        modelDetail.setMeasures(List.of(measure));
        ModelReq modelReq = new ModelReq();
        modelReq.setId(12L);
        modelReq.setModelDetail(modelDetail);

        DimensionResp savedDimension = new DimensionResp();
        savedDimension.setBizName("order_date");
        savedDimension.setExpr("order_date");
        savedDimension.setName("旧下单日期");
        savedDimension.setDescription("Manual dimension description");
        savedDimension.setAlias("Manual date alias");
        savedDimension.setExt(Map.of(ManualCorrectionKeys.DESCRIPTION, true));
        MetricResp savedMetric = new MetricResp();
        savedMetric.setBizName("order_amount");
        savedMetric.setName("订单金额");
        savedMetric.setDescription("Manual metric description");
        savedMetric.setAlias("Manual amount alias");
        savedMetric.setExt(Map.of(ManualCorrectionKeys.ALIAS, true));
        Mockito.when(dimensionService.getDimensions(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(savedDimension));
        Mockito.when(metricService.getMetrics(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(savedMetric));

        ReflectionTestUtils.invokeMethod(modelService, "restoreManuallyCorrectedFields", modelReq);

        Assertions.assertEquals("Manual dimension description", dimension.getDescription());
        Assertions.assertEquals("AI date alias", dimension.getAlias());
        Assertions.assertEquals("AI metric description", measure.getDescription());
        Assertions.assertEquals("Manual amount alias", measure.getAlias());
    }

    @Test
    void restoreManuallyCorrectedFieldsSkipsAmbiguousBizNameMatches() {
        DimensionService dimensionService = Mockito.mock(DimensionService.class);
        MetricService metricService = Mockito.mock(MetricService.class);
        ModelServiceImpl modelService = new ModelServiceImpl(null, null, dimensionService,
                metricService, null, null, null, null, null, null);

        Dimension dimension = new Dimension();
        dimension.setBizName("order_date");
        dimension.setName("下单日期");
        dimension.setDescription("AI dimension description");
        dimension.setAlias("AI date alias");
        ModelDetail modelDetail = new ModelDetail();
        modelDetail.setDimensions(List.of(dimension));
        ModelReq modelReq = new ModelReq();
        modelReq.setId(12L);
        modelReq.setModelDetail(modelDetail);

        DimensionResp firstSavedDimension = new DimensionResp();
        firstSavedDimension.setBizName("order_date");
        firstSavedDimension.setName("下单日期");
        firstSavedDimension.setDescription("First manual description");
        firstSavedDimension.setAlias("First manual alias");
        firstSavedDimension.setExt(Map.of(ManualCorrectionKeys.DESCRIPTION, true));
        DimensionResp secondSavedDimension = new DimensionResp();
        secondSavedDimension.setBizName("order_date");
        secondSavedDimension.setName("下单日期");
        secondSavedDimension.setDescription("Second manual description");
        secondSavedDimension.setAlias("Second manual alias");
        secondSavedDimension.setExt(Map.of(ManualCorrectionKeys.ALIAS, true));
        Mockito.when(dimensionService.getDimensions(Mockito.any(MetaFilter.class)))
                .thenReturn(List.of(firstSavedDimension, secondSavedDimension));
        Mockito.when(metricService.getMetrics(Mockito.any(MetaFilter.class))).thenReturn(List.of());

        ReflectionTestUtils.invokeMethod(modelService, "restoreManuallyCorrectedFields", modelReq);

        Assertions.assertEquals("AI dimension description", dimension.getDescription());
        Assertions.assertEquals("AI date alias", dimension.getAlias());
    }

    @Test
    void updateModelByDimAndMetricPreservesMeasuresWhenAddingFieldMetric() {
        ModelRepository modelRepository = Mockito.mock(ModelRepository.class);
        ModelService modelService = mockModelService(modelRepository);

        ModelDetail existingDetail = new ModelDetail();
        existingDetail.setMeasures(Lists.newArrayList(
                new Measure("播放量", "js_play_cnt", "sum", 1),
                new Measure("下载量", "down_cnt", "sum", 1)));
        ModelDO modelDO = new ModelDO();
        modelDO.setId(7L);
        modelDO.setModelDetail(JsonUtil.toString(existingDetail));
        when(modelRepository.getModelById(7L)).thenReturn(modelDO);

        MetricReq fieldMetric = new MetricReq();
        fieldMetric.setModelId(7L);
        fieldMetric.setName("歌手数");
        fieldMetric.setBizName("singer_count");
        fieldMetric.setMetricDefineType(MetricDefineType.FIELD);
        MetricDefineByFieldParams fieldParams = new MetricDefineByFieldParams();
        fieldParams.setExpr("count(distinct singer_name)");
        fieldParams.setFields(Lists.newArrayList(new FieldParam("singer_name")));
        fieldMetric.setMetricDefineByFieldParams(fieldParams);

        modelService.updateModelByDimAndMetric(7L, null, Lists.newArrayList(fieldMetric),
                User.getDefaultUser());

        ModelDetail saved = JsonUtil.toObject(modelDO.getModelDetail(), ModelDetail.class);
        Assertions.assertEquals(2, saved.getMeasures().size());
        Assertions.assertEquals("js_play_cnt", saved.getMeasures().get(0).getBizName());
        Assertions.assertEquals("sum", saved.getMeasures().get(0).getAgg());

        // MEASURE-type metric updates should still update existing measures properly
        MetricReq measureMetric = new MetricReq();
        measureMetric.setModelId(7L);
        measureMetric.setName("播放量");
        measureMetric.setBizName("js_play_cnt");
        measureMetric.setMetricDefineType(MetricDefineType.MEASURE);
        MetricDefineByMeasureParams measureParams = new MetricDefineByMeasureParams();
        measureParams.setExpr("js_play_cnt");
        measureParams.setMeasures(Lists.newArrayList(new Measure("总播放量", "js_play_cnt", "SUM", 1)));
        measureMetric.setMetricDefineByMeasureParams(measureParams);

        modelService.updateModelByDimAndMetric(7L, null, Lists.newArrayList(measureMetric),
                User.getDefaultUser());

        ModelDetail updated = JsonUtil.toObject(modelDO.getModelDetail(), ModelDetail.class);
        Assertions.assertEquals(2, updated.getMeasures().size());
        Assertions.assertEquals("SUM", updated.getMeasures().get(0).getAgg());
        Assertions.assertEquals("总播放量", updated.getMeasures().get(0).getName());
    }

    private ModelService mockModelService(ModelRepository modelRepository) {
        MetricService metricService = Mockito.mock(MetricService.class);
        DimensionService dimensionService = Mockito.mock(DimensionService.class);
        DatabaseService databaseService = Mockito.mock(DatabaseService.class);
        DomainService domainService = Mockito.mock(DomainService.class);
        UserService userService = Mockito.mock(UserService.class);
        DateInfoRepository dateInfoRepository = Mockito.mock(DateInfoRepository.class);
        DataSetService viewService = Mockito.mock(DataSetService.class);
        ModelRelaService modelRelaService = Mockito.mock(ModelRelaService.class);
        ApplicationEventPublisher eventPublisher = Mockito.mock(ApplicationEventPublisher.class);
        return new ModelServiceImpl(modelRepository, databaseService, dimensionService,
                metricService, domainService, userService, viewService, dateInfoRepository,
                modelRelaService, eventPublisher);
    }

    private ModelReq mockModelReq() {
        ModelReq modelReq = new ModelReq();
        modelReq.setId(1L);
        modelReq.setName("PVUV统计");
        modelReq.setBizName("s2_pv_uv_statis");
        modelReq.setDescription("PVUV统计");
        modelReq.setDatabaseId(1L);
        modelReq.setAlias("访问次数统计,PVUV统计");
        modelReq.setAdmins(Lists.newArrayList("admin", "tom"));
        modelReq.setViewers(Lists.newArrayList("alice", "lucy"));
        ModelDetail modelDetail = new ModelDetail();
        List<Identify> identifiers = new ArrayList<>();
        identifiers.add(new Identify("用户名", IdentifyType.primary.name(), "user_name"));
        modelDetail.setIdentifiers(identifiers);
        List<Dimension> dimensions = new ArrayList<>();
        Dimension dimension1 = new Dimension("", "imp_date", DimensionType.partition_time, 0);
        dimension1.setTypeParams(new DimensionTimeTypeParams());
        dimensions.add(dimension1);
        Dimension dimension2 = new Dimension("", "page", DimensionType.categorical, 0);
        dimension2.setExpr("page");
        dimensions.add(dimension2);
        modelDetail.setDimensions(dimensions);
        List<Measure> measures = new ArrayList<>();
        Measure measure1 = new Measure("访问次数", "pv", AggOperatorEnum.SUM.name(), 1);
        measures.add(measure1);
        Measure measure2 = new Measure("访问人数", "uv", AggOperatorEnum.COUNT_DISTINCT.name(), 1);
        measures.add(measure2);
        modelDetail.setMeasures(measures);
        modelDetail.setSqlQuery(
                "SELECT imp_date, user_name, page, 1 as pv, user_name as uv FROM s2_pv_uv_statis");
        modelDetail.setQueryType("sql_query");
        modelReq.setDomainId(1L);
        modelReq.setFilterSql("where user_name = 'alice'");
        modelReq.setModelDetail(modelDetail);
        return modelReq;
    }

    private ModelReq mockModelReq_update() {
        ModelReq modelReq = new ModelReq();
        modelReq.setId(1L);
        modelReq.setName("PVUV统计_a");
        modelReq.setBizName("s2_pv_uv_statis_a");
        modelReq.setDescription("PVUV统计_a");
        modelReq.setDatabaseId(2L);
        modelReq.setDomainId(1L);
        modelReq.setAlias("访问次数统计,PVUV统计");
        modelReq.setAdmins(Lists.newArrayList("admin"));
        modelReq.setViewers(Lists.newArrayList("alice"));
        ModelDetail modelDetail = new ModelDetail();
        List<Identify> identifiers = new ArrayList<>();
        identifiers.add(new Identify("用户名_a", IdentifyType.primary.name(), "user_name_a"));
        modelDetail.setIdentifiers(identifiers);

        List<Dimension> dimensions = new ArrayList<>();
        Dimension dimension1 = new Dimension("", "imp_date_a", DimensionType.partition_time, 0);
        dimension1.setTypeParams(new DimensionTimeTypeParams());
        dimensions.add(dimension1);
        Dimension dimension2 = new Dimension("", "page_a", DimensionType.categorical, 0);
        dimension2.setExpr("page_a");
        dimensions.add(dimension2);
        modelDetail.setDimensions(dimensions);

        List<Measure> measures = new ArrayList<>();
        Measure measure1 = new Measure("访问次数_a", "pv_a", AggOperatorEnum.SUM.name(), 1);
        measures.add(measure1);

        Measure measure2 = new Measure("访问人数_a", "uv_a", AggOperatorEnum.COUNT_DISTINCT.name(), 1);
        measures.add(measure2);

        modelDetail.setMeasures(measures);
        modelDetail.setSqlQuery("SELECT imp_date_a, user_name_a, page_a, 1 as pv_a,"
                + " user_name as uv_a FROM s2_pv_uv_statis");
        modelDetail.setQueryType("sql_query");
        modelReq.setDomainId(1L);
        modelReq.setFilterSql("where user_name = 'tom'");
        modelReq.setModelDetail(modelDetail);
        return modelReq;
    }

    private ModelReq mockModelReq_updateAdmin() {
        ModelReq modelReq = new ModelReq();
        modelReq.setId(1L);
        modelReq.setName("PVUV统计");
        modelReq.setBizName("s2_pv_uv_statis");
        ModelDetail modelDetail = new ModelDetail();
        List<Identify> identifiers = new ArrayList<>();
        identifiers.add(new Identify("用户名", IdentifyType.primary.name(), "user_name"));
        modelDetail.setIdentifiers(identifiers);
        List<Dimension> dimensions = new ArrayList<>();
        Dimension dimension1 = new Dimension("", "imp_date", DimensionType.partition_time, 0);
        dimension1.setTypeParams(new DimensionTimeTypeParams());
        dimensions.add(dimension1);
        Dimension dimension2 = new Dimension("", "page", DimensionType.categorical, 0);
        dimension2.setExpr("page");
        dimensions.add(dimension2);
        modelDetail.setDimensions(dimensions);
        List<Measure> measures = new ArrayList<>();
        Measure measure1 = new Measure("访问次数", "pv", AggOperatorEnum.SUM.name(), 1);
        measures.add(measure1);
        Measure measure2 = new Measure("访问人数", "uv", AggOperatorEnum.COUNT_DISTINCT.name(), 1);
        measures.add(measure2);
        modelDetail.setMeasures(measures);
        modelDetail.setSqlQuery("SELECT imp_date, user_name, page, 1 as pv, "
                + "user_name as uv FROM s2_pv_uv_statis");
        modelDetail.setQueryType("sql_query");
        modelReq.setModelDetail(modelDetail);
        return modelReq;
    }

    private ModelResp buildExpectedModelResp() {
        ModelResp modelResp = new ModelResp();
        modelResp.setName("PVUV统计");
        modelResp.setBizName("s2_pv_uv_statis");
        modelResp.setDescription("PVUV统计");
        modelResp.setDatabaseId(1L);
        modelResp.setDomainId(1L);
        modelResp.setAlias("访问次数统计,PVUV统计");
        modelResp.setAdmins(Lists.newArrayList("admin", "tom"));
        modelResp.setViewers(Lists.newArrayList("alice", "lucy"));
        modelResp.setStatus(StatusEnum.ONLINE.getCode());
        modelResp.createdBy("admin");
        ModelDetail modelDetail = new ModelDetail();
        List<Identify> identifiers = new ArrayList<>();
        identifiers.add(new Identify("用户名", IdentifyType.primary.name(), "user_name"));
        modelDetail.setIdentifiers(identifiers);

        List<Dimension> dimensions = new ArrayList<>();
        Dimension dimension1 = new Dimension("", "imp_date", DimensionType.partition_time, 0);
        dimension1.setTypeParams(new DimensionTimeTypeParams());
        dimensions.add(dimension1);
        Dimension dimension2 = new Dimension("", "page", DimensionType.categorical, 0);
        dimension2.setExpr("page");
        dimensions.add(dimension2);
        modelDetail.setDimensions(dimensions);

        List<Measure> measures = new ArrayList<>();
        Measure measure1 = new Measure("访问次数", "s2_pv_uv_statis_pv", AggOperatorEnum.SUM.name(), 1);
        measure1.setExpr("pv");
        measures.add(measure1);

        Measure measure2 =
                new Measure("访问人数", "s2_pv_uv_statis_uv", AggOperatorEnum.COUNT_DISTINCT.name(), 1);
        measure2.setExpr("uv");
        measures.add(measure2);

        modelDetail.setMeasures(measures);
        modelDetail.setSqlQuery(
                "SELECT imp_date, user_name, page, 1 as pv, user_name as uv FROM s2_pv_uv_statis");
        modelDetail.setQueryType("sql_query");
        modelResp.setModelDetail(modelDetail);
        modelResp.setId(1L);
        modelResp.setFilterSql("where user_name = 'alice'");
        return modelResp;
    }

    private ModelResp buildExpectedModelResp_update() {
        ModelResp modelResp = new ModelResp();
        modelResp.setName("PVUV统计_a");
        modelResp.setBizName("s2_pv_uv_statis_a");
        modelResp.setDescription("PVUV统计_a");
        modelResp.setDatabaseId(2L);
        modelResp.setDomainId(1L);
        modelResp.setStatus(StatusEnum.ONLINE.getCode());
        modelResp.setAlias("访问次数统计,PVUV统计");
        modelResp.setAdmins(Lists.newArrayList("admin"));
        modelResp.setViewers(Lists.newArrayList("alice"));
        ModelDetail modelDetail = new ModelDetail();
        List<Identify> identifiers = new ArrayList<>();
        identifiers.add(new Identify("用户名_a", IdentifyType.primary.name(), "user_name_a"));
        modelDetail.setIdentifiers(identifiers);

        List<Dimension> dimensions = new ArrayList<>();
        Dimension dimension1 = new Dimension("", "imp_date_a", DimensionType.partition_time, 0);
        dimension1.setTypeParams(new DimensionTimeTypeParams());
        dimensions.add(dimension1);
        Dimension dimension2 = new Dimension("", "page_a", DimensionType.categorical, 0);
        dimension2.setExpr("page_a");
        dimensions.add(dimension2);
        modelDetail.setDimensions(dimensions);

        List<Measure> measures = new ArrayList<>();
        Measure measure1 =
                new Measure("访问次数_a", "s2_pv_uv_statis_a_pv_a", AggOperatorEnum.SUM.name(), 1);
        measure1.setExpr("pv_a");
        measures.add(measure1);

        Measure measure2 = new Measure("访问人数_a", "s2_pv_uv_statis_a_uv_a",
                AggOperatorEnum.COUNT_DISTINCT.name(), 1);
        measure2.setExpr("uv_a");
        measures.add(measure2);

        modelDetail.setMeasures(measures);
        modelDetail.setSqlQuery("SELECT imp_date_a, user_name_a, page_a, 1 as pv_a, "
                + "user_name as uv_a FROM s2_pv_uv_statis");
        modelDetail.setQueryType("sql_query");
        modelResp.setModelDetail(modelDetail);
        modelResp.setId(1L);
        modelResp.setFilterSql("where user_name = 'tom'");
        return modelResp;
    }
}

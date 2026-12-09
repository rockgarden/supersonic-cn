package com.tencent.supersonic.headless.server.service;

import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.MetaFilter;
import com.tencent.supersonic.headless.api.pojo.request.DataSetDescMockReq;
import com.tencent.supersonic.headless.api.pojo.request.DataSetReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryDataSetReq;
import com.tencent.supersonic.headless.api.pojo.request.SemanticQueryReq;
import com.tencent.supersonic.headless.api.pojo.response.DataSetAuthResp;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;

import java.util.List;
import java.util.Map;

public interface DataSetService {

    String mockDataSetDescription(DataSetDescMockReq req, User user);

    DataSetResp save(DataSetReq dataSetReq, User user);

    DataSetResp update(DataSetReq dataSetReq, User user);

    DataSetResp getDataSet(Long id);

    List<DataSetResp> getDataSetList(MetaFilter metaFilter);

    List<DataSetResp> getDataSetList(Long domainId, List<Integer> statuCodesList);

    List<DataSetResp> getDataSetList(Long domainId, List<Integer> statuCodesList, String name);

    void delete(Long id, User user);

    Map<Long, List<Long>> getModelIdToDataSetIds(List<Long> dataSetIds, User user);

    Map<Long, List<Long>> getModelIdToDataSetIds();

    List<DataSetResp> getDataSets(String dataSetName, User user);

    List<DataSetResp> getDataSets(List<String> dataSetNames, User user);

    List<DataSetResp> getDataSetsInheritAuth(User user, Long domainId);

    /**
     * 我的数据 - 全量数据集授权总览。
     * 返回所有非删除状态的数据集，并标注当前用户的可查询(授权)状态与管理权限。
     */
    List<DataSetAuthResp> getMyDataList(User user);

    SemanticQueryReq convert(QueryDataSetReq queryDataSetReq);

    Long getDataSetIdFromSql(String sql, User user);
}

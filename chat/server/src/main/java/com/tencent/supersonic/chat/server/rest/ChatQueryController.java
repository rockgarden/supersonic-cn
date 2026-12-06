package com.tencent.supersonic.chat.server.rest;

import com.tencent.supersonic.auth.api.authentication.utils.UserHolder;
import com.tencent.supersonic.chat.api.pojo.request.*;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryDebugTraceResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.DebugTraceService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.request.DimensionValueReq;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.apache.commons.collections.CollectionUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** query controller */
@RestController
@RequestMapping({"/api/chat/query", "/openapi/chat/query"})
public class ChatQueryController {

    @Autowired
    private ChatQueryService chatQueryService;

    @Autowired
    private DebugTraceService debugTraceService;

    @PostMapping("search")
    public Object search(@RequestBody ChatParseReq chatParseReq, HttpServletRequest request,
            HttpServletResponse response) {
        chatParseReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.search(chatParseReq);
    }

    @PostMapping("searchAllAgent")
    public Object searchAllAgent(@RequestBody ChatParseReq chatParseReq, HttpServletRequest request,
                         HttpServletResponse response) {
        chatParseReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.searchAllAgent(chatParseReq);
    }


    @PostMapping("parse")
    public Object parse(@RequestBody ChatParseReq chatParseReq, HttpServletRequest request,
            HttpServletResponse response) throws Exception {
        chatParseReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.parse(chatParseReq);
    }

    @PostMapping("executeDecomposed")
    public Object executeDecomposed(@RequestBody ChatParseReq chatParseReq,
            HttpServletRequest request, HttpServletResponse response) {
        chatParseReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.executeDecomposed(chatParseReq);
    }

    @PostMapping("execute")
    public Object execute(@RequestBody ChatExecuteReq chatExecuteReq, HttpServletRequest request,
            HttpServletResponse response) throws Exception {
        chatExecuteReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.execute(chatExecuteReq);
    }

    @PostMapping("getExecuteSummary")
    public Object getExecuteSummary(@RequestBody ChatExecuteReq chatExecuteReq,
            HttpServletRequest request, HttpServletResponse response) {
        chatExecuteReq.setUser(UserHolder.findUser(request, response));
        QueryResult res = chatQueryService.getTextSummary(chatExecuteReq);
        return res;
    }

    @PostMapping("/")
    public Object query(@RequestBody ChatParseReq chatParseReq, HttpServletRequest request,
            HttpServletResponse response) throws Exception {
        User user = UserHolder.findUser(request, response);
        chatParseReq.setUser(user);
        QueryResult queryResult = chatQueryService.parseAndExecute(chatParseReq);
        if (queryResult == null) {
            throw new InvalidArgumentException("parser error,no selectedParses");
        }
        return queryResult;
    }

    @PostMapping("queryData")
    public Object queryData(@RequestBody ChatQueryDataReq chatQueryDataReq,
            HttpServletRequest request, HttpServletResponse response) throws Exception {
        chatQueryDataReq.setUser(UserHolder.findUser(request, response));
        return chatQueryService.queryData(chatQueryDataReq, UserHolder.findUser(request, response));
    }

    @PostMapping("queryDimensionValue")
    public Object queryDimensionValue(@RequestBody @Valid DimensionValueReq dimensionValueReq,
            HttpServletRequest request, HttpServletResponse response) throws Exception {
        return chatQueryService.queryDimensionValue(dimensionValueReq,
                UserHolder.findUser(request, response));
    }

    @PostMapping("parseAndExecute")
    public Object parseAndExecute(@RequestBody List<ChatPaseAndExecuteReq> chatPaseAndExecuteReqs,
            HttpServletRequest request, HttpServletResponse response) throws Exception {

        if (CollectionUtils.isEmpty(chatPaseAndExecuteReqs)) {
            throw new InvalidArgumentException("parseAndExecute error,no Param");
        }
        return chatQueryService.parseAndExecuteEncapsulation(chatPaseAndExecuteReqs,
                UserHolder.findUser(request, response));

    }
    /**
     * 导出查询结果
     *
     * @param queryId 查询ID
     * @param response HttpServletResponse
     */
    @GetMapping("/export/{queryId}")
    public void exportQueryResult(@PathVariable Long queryId, HttpServletResponse response) {
        // 1. 根据queryId获取查询结果（实际项目中从数据库或缓存获取）
        QueryResult queryResult = chatQueryService.executeNoLimit(queryId);
        chatQueryService.exportExcel(queryId,queryResult,response);

    }

    @GetMapping("/{queryId}/debugTrace")
    public QueryDebugTraceResp getDebugTrace(@PathVariable Long queryId,
            HttpServletRequest request, HttpServletResponse response) {
        User user = UserHolder.findUser(request, response);
        return debugTraceService.getDebugTrace(queryId, user);
    }
}

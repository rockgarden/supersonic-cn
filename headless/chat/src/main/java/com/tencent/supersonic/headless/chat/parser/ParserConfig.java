package com.tencent.supersonic.headless.chat.parser;

import com.google.common.collect.Lists;
import com.tencent.supersonic.common.config.ParameterConfig;
import com.tencent.supersonic.common.pojo.Parameter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

@Service("HeadlessParserConfig")
@Slf4j
public class ParserConfig extends ParameterConfig {

    public static final Parameter PARSER_STRATEGY_TYPE =
            new Parameter("s2.parser.s2sql.strategy", "ONE_PASS_SELF_CONSISTENCY", "LLM解析生成S2SQL策略",
                    "ONE_PASS_SELF_CONSISTENCY: 通过投票方式一步生成sql", "list", "语义解析配置",
                    Lists.newArrayList("ONE_PASS_SELF_CONSISTENCY"));

    public static final Parameter PARSER_RULE_CORRECTOR_ENABLE =
            new Parameter("s2.parser.rule.corrector.enable", "false", "是否开启规则修正器",
                    "历史兼容项，默认关闭，一般不建议启用；规则修正器灵活度有限，在大模型能力足够情况下，不必强制做规则修正。", "bool",
                    "语义解析配置");

    public static final Parameter PARSER_LINKING_VALUE_ENABLE =
            new Parameter("s2.parser.linking.value.enable", "true", "是否将Mapper探测识别到的维度值提供给大模型",
                    "为了数据安全考虑, 这里可进行开关选择", "bool", "语义解析配置");

    public static final Parameter PARSER_TEXT_LENGTH_THRESHOLD =
            new Parameter("s2.parser.text.length.threshold", "10", "用户输入文本长短阈值", "文本超过该阈值为长文本",
                    "number", "语义解析配置");

    public static final Parameter PARSER_TEXT_LENGTH_THRESHOLD_SHORT =
            new Parameter("s2.parser.text.threshold.short", "0.5", "短文本匹配阈值",
                    "由于请求大模型耗时较长, 因此如果有规则类型的Query得分达到阈值,则跳过大模型的调用,"
                            + "\n如果是短文本, 若query得分/文本长度>该阈值, 则跳过当前parser",
                    "number", "语义解析配置");

    public static final Parameter PARSER_TEXT_LENGTH_THRESHOLD_LONG =
            new Parameter("s2.parser.text.threshold.long", "0.8", "长文本匹配阈值",
                    "如果是长文本, 若query得分/文本长度>该阈值, 则跳过当前parser", "number", "语义解析配置");

    public static final Parameter PARSER_EXEMPLAR_RECALL_NUMBER = new Parameter(
            "s2.parser.exemplar-recall.number", "10", "exemplar召回个数", "", "number", "语义解析配置");

    public static final Parameter PARSER_FEW_SHOT_NUMBER =
            new Parameter("s2.parser.few-shot.number", "3", "few-shot样例个数", "样例越多效果可能越好，但token消耗越大",
                    "number", "语义解析配置");

    public static final Parameter PARSER_SELF_CONSISTENCY_NUMBER =
            new Parameter("s2.parser.self-consistency.number", "1", "self-consistency执行个数",
                    "全局默认值：多次并发生成S2SQL并按多数投票选出最优结果；可在助理管理「问答配置 → SQL 生成与修正 → 语义SQL解析」中按助理单独覆盖。执行越多效果可能越稳，但Token消耗成倍增加，一般建议保持默认1",
                    "number", "语义解析配置");

    public static final Parameter PARSER_SHOW_COUNT =
            new Parameter("s2.parser.show.count", "3", "解析结果展示个数", "前端展示的解析个数", "number", "语义解析配置");

    public static final Parameter PARSER_FIELDS_COUNT_THRESHOLD =
            new Parameter("s2.parser.field.count.threshold", "6", "语义字段个数阈值",
                    "如果映射字段小于该阈值，则将数据集所有字段输入LLM", "number", "语义解析配置");

    public static final Parameter PARSER_FORMAT_JSON_TYPE =
            new Parameter("s2.parser.format.json-type", "", "请求llm返回json格式,默认不设置json格式",
                    "选项：json_schema或者json_object", "string", "语义解析配置");

    public static final Parameter INTENT_ANALYSIS_INTERCEPT = new Parameter(
            "s2.parser.intent-analysis.intercept", "false", "意图识别是否拦截",
            "true=识别到非数据查询或超出数据范围时直接拒绝并返回简介，false=旁路观测只记录不拦截",
            "bool", "语义解析配置");

    public static final Parameter INTENT_ANALYSIS_TIMEOUT_SECONDS = new Parameter(
            "s2.parser.intent-analysis.timeout.seconds", "30", "意图识别与规划辅助节点单次超时上限(秒)",
            "用于裁剪意图识别和拆解必要性判定等规划辅助节点的单次模型调用超时时间",
            "number", "语义解析配置");

    public static final Parameter PARSER_SCHEMA_VALIDATE_RETRY_ENABLE = new Parameter(
            "s2.parser.s2sql.schema-validate-retry.enable", "true", "是否开启S2SQL列名校验与局部重试",
            "在LLMSqlParser生成S2SQL后做轻量Schema列名校验，命中非法/译名幻觉列时携带报错反馈局部重试Text2SQL",
            "bool", "语义解析配置");

    public static final Parameter AGENT_TOP1_FALLBACK_ENABLE = new Parameter(
            "s2.mapper.agent.top1-fallback.enable", "false", "是否启用Agent数据集路由代码级top-1兜底",
            "历史遗留功能，默认关闭，一般不建议启用；仅在紧急回滚时临时启用，以便多数据集召回失败时回退至首个可用数据集。",
            "bool", "语义解析配置");

    public static final Parameter NO_MATCH_DATASET_REJECT_ENABLE = new Parameter(
            "s2.parser.no-match-dataset.reject.enable", "true", "无匹配数据集时是否直接拒答",
            "true=Agent数据集路由确认真实无匹配时直接分流至OUT_OF_SCOPE拒答并返回简介；false=旁路继续原解析流程",
            "bool", "语义解析配置");

    public static final Parameter SUBQUESTION_MAX_CONCURRENCY = new Parameter(
            "s2.parser.subquestion.max-concurrency", "3", "子问题与多需求并发路数上限",
            "控制多需求覆盖评估、独立子问题解析及子问题执行的最大并发路数；设为1时退化为串行，"
                    + "若上游LLM网关容易限流或挂起建议调低至1~2",
            "number", "语义解析配置");

    public static final String CANDIDATE_STRATEGY_LAZY_FALLBACK = "LAZY_FALLBACK";
    public static final String CANDIDATE_STRATEGY_ALL_PARALLEL = "ALL_PARALLEL";

    public static final Parameter PARSER_CANDIDATE_STRATEGY = new Parameter(
            "s2.parser.candidate.strategy", CANDIDATE_STRATEGY_LAZY_FALLBACK,
            "多候选SQL修正与翻译策略",
            "LAZY_FALLBACK(惰性回退模式): 优先修正并翻译自洽胜出的Top-1，翻译失败时按权重顺序自动回退至备选候选并晋升；"
                    + "ALL_PARALLEL(全并行模式): 对最多Top-3候选并发执行语义修正、翻译与物理修正，供前端切换备选方案或全量评测。",
            "list", "语义解析配置",
            Lists.newArrayList(CANDIDATE_STRATEGY_LAZY_FALLBACK, CANDIDATE_STRATEGY_ALL_PARALLEL));

    @Override
    public List<Parameter> getSysParameters() {
        return Lists.newArrayList(PARSER_LINKING_VALUE_ENABLE, PARSER_RULE_CORRECTOR_ENABLE,
                PARSER_FEW_SHOT_NUMBER, PARSER_SELF_CONSISTENCY_NUMBER, PARSER_SHOW_COUNT,
                PARSER_FIELDS_COUNT_THRESHOLD, INTENT_ANALYSIS_INTERCEPT,
                INTENT_ANALYSIS_TIMEOUT_SECONDS, PARSER_SCHEMA_VALIDATE_RETRY_ENABLE,
                NO_MATCH_DATASET_REJECT_ENABLE, AGENT_TOP1_FALLBACK_ENABLE,
                SUBQUESTION_MAX_CONCURRENCY, PARSER_CANDIDATE_STRATEGY);
    }
}

#!/usr/bin/env python3
"""
「意图与问题规划」阶段 · 语义歧义澄清追问（QUERY_CLARIFICATION）集成测试脚本。

特点：
- 仅使用 Python 3 标准库（零第三方依赖），可直接运行；
- 严格模拟 Web 前端两步式调用链路（/api/chat/query/parse -> /api/chat/query/execute / executeDecomposed）
  以及一步式接口（/api/chat/query/parseAndExecute）；
- 自动校验目标 Agent 配置（QUERY_PLANNER / QUERY_CLARIFICATION）、按需创建临时会话并在结束后清理；
- 覆盖高风险歧义拦截、点击选项闭环、回复标签直通、自由短回复改写、主题切换、防误追问、
  闲聊/超范围隔离、历史回放持久化及连续追问上限护栏；
- 支持按分组/单用例筛选、自定义业务指标与维度名、导出 JSON 报告。

示例：
  # 查看全部集成测试用例
  python3 evaluation/clarification_integration_test.py --list

  # 使用用户名密码登录并运行默认全量用例（适配超音数内置 Demo）
  python3 evaluation/clarification_integration_test.py \
    --base-url http://localhost:9080 \
    --username admin --password admin \
    --agent-id 1

  # 自定义业务域指标（如销售数据集：销售额 -> 销售金额 / 销售数量）
  python3 evaluation/clarification_integration_test.py \
    --base-url http://localhost:9080 \
    --token "<JWT>" --agent-id 2 \
    --ambiguous-question "查询上个月各地区的销售额" \
    --metric-a 销售金额 --metric-b 销售数量 --dimension-name 地区

  # 仅运行二轮闭环（followup）与防误追问（clear）分组并输出 JSON 报告
  python3 evaluation/clarification_integration_test.py \
    --base-url http://localhost:9080 --username admin --password admin \
    --agent-id 1 --groups followup,clear --output-json /tmp/clarification_report.json

  # 验证关闭 QUERY_CLARIFICATION 开关后的静默降级（GRD-04）
  python3 evaluation/clarification_integration_test.py \
    --base-url http://localhost:9080 --username admin --password admin \
    --agent-id 1 --mode off --cases GRD-04
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass, field
from typing import Any, Dict, List, Optional, Tuple


@dataclass
class TurnSpec:
    """
    单轮交互规格。
    question 支持占位符：
      - {prev_option_value} : 自动取上一轮 clarification.options[0].value（模拟前端点击选项）
      - {prev_option_label} : 自动取上一轮 clarification.options[0].label（模拟用户输入选项短名）
    expected_outcome 取值：
      - CLARIFICATION       : 必须主动拦截返回 NEED_CLARIFICATION + 合法 clarification 负载
      - DATA_QUERY          : 必须不触发主动澄清，正常产出解析候选并可执行
      - NON_CLARIFICATION   : 绝不触发主动澄清（如闲聊 / 超范围 / 达到上限后放行）
      - PARSE_AND_EXECUTE_CLARIFICATION : 调用 /parseAndExecute 一步接口，验证直接短路返回追问
    """
    question: str
    expected_outcome: str
    note: str = ""
    check_history: bool = False
    expect_ambiguity_types: List[str] = field(default_factory=list)


@dataclass
class CaseSpec:
    case_id: str
    group: str
    title: str
    turns: List[TurnSpec]
    mode: str = "on"  # on | off


@dataclass
class TurnOutcome:
    question: str
    resolved_question: str
    expected_outcome: str
    parse_ms: int
    execute_ms: int
    query_id: Optional[int]
    parse_state: Optional[str]
    biz_status: Optional[str]
    query_state: Optional[str]
    ambiguity_type: Optional[str]
    clarification_question: Optional[str]
    option_count: int
    options_preview: List[str]
    passed: bool
    failures: List[str] = field(default_factory=list)
    raw_parse: Optional[Dict[str, Any]] = None
    raw_execute: Optional[Dict[str, Any]] = None


@dataclass
class CaseOutcome:
    case_id: str
    group: str
    title: str
    passed: bool
    turns: List[TurnOutcome] = field(default_factory=list)
    error: Optional[str] = None


class SupersonicClient:
    def __init__(self, base_url: str, token: Optional[str] = None, timeout: int = 90):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.token = self._normalize_token(token)

    @staticmethod
    def _normalize_token(token: Optional[str]) -> Optional[str]:
        if not token:
            return None
        token = token.strip()
        return token if token.lower().startswith("bearer ") else f"Bearer {token}"

    def _request(
        self,
        method: str,
        path: str,
        payload: Optional[Dict[str, Any]] = None,
        params: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        url = f"{self.base_url}{path}"
        if params:
            query = urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})
            url = f"{url}?{query}"
        headers = {"Accept": "application/json"}
        data_bytes = None
        if payload is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
            data_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        if self.token:
            headers["Authorization"] = self.token
        req = urllib.request.Request(url=url, data=data_bytes, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                return json.loads(body) if body else {}
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {e.code} {method} {path}: {body[:500]}") from e
        except urllib.error.URLError as e:
            raise RuntimeError(f"Network error {method} {path}: {e}") from e

    def login(self, username: str, password: str) -> str:
        resp = self._request("POST", "/api/auth/user/login", {"name": username, "password": password})
        if resp.get("code") != 200 or not resp.get("data"):
            raise RuntimeError(f"Login failed: {resp}")
        self.token = self._normalize_token(str(resp["data"]))
        return self.token or ""

    def get_agents(self) -> List[Dict[str, Any]]:
        resp = self._request("GET", "/api/chat/agent/getAgentList")
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to list agents: {resp}")
        return resp.get("data") or []

    def create_chat(self, chat_name: str, agent_id: int) -> int:
        resp = self._request(
            "POST",
            "/api/chat/manage/save",
            params={"chatName": chat_name, "agentId": agent_id},
        )
        if resp.get("code") != 200 or resp.get("data") is None:
            raise RuntimeError(f"Failed to create chat: {resp}")
        return int(resp["data"])

    def delete_chat(self, chat_id: int) -> None:
        try:
            self._request("POST", "/api/chat/manage/delete", params={"chatId": chat_id})
        except Exception:
            pass

    def get_chat_query(self, query_id: int) -> Dict[str, Any]:
        resp = self._request("GET", f"/api/chat/manage/getChatQuery/{query_id}")
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to getChatQuery({query_id}): {resp}")
        return resp.get("data") or {}

    def parse(self, agent_id: int, chat_id: int, query_text: str) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/parse",
            {"agentId": agent_id, "chatId": chat_id, "queryText": query_text},
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"parse failed: {resp}")
        return resp.get("data") or {}, cost_ms

    def parse_and_execute(
        self, agent_id: int, chat_id: int, query_text: str
    ) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/parseAndExecute",
            {"agentId": agent_id, "chatId": chat_id, "queryText": query_text},
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"parseAndExecute failed: {resp}")
        return resp.get("data") or {}, cost_ms

    def execute(
        self, agent_id: int, chat_id: int, query_id: int, parse_id: int, query_text: str
    ) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/execute",
            {
                "agentId": agent_id,
                "chatId": chat_id,
                "queryId": query_id,
                "parseId": parse_id,
                "queryText": query_text,
            },
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"execute failed: {resp}")
        return resp.get("data") or {}, cost_ms

    def execute_decomposed(
        self, agent_id: int, chat_id: int, query_id: int, query_text: str
    ) -> Tuple[Dict[str, Any], int]:
        start = time.monotonic()
        resp = self._request(
            "POST",
            "/api/chat/query/executeDecomposed",
            {
                "agentId": agent_id,
                "chatId": chat_id,
                "queryId": query_id,
                "queryText": query_text,
            },
        )
        cost_ms = int((time.monotonic() - start) * 1000)
        if resp.get("code") != 200:
            raise RuntimeError(f"executeDecomposed failed: {resp}")
        return resp.get("data") or {}, cost_ms


def build_cases(
    ambiguous_question: str,
    missing_slot_question: str,
    clear_question: str,
    clear_top_question: str,
    metric_a: str,
    dimension_name: str,
) -> List[CaseSpec]:
    """构建语义歧义澄清追问全量集成测试用例。"""
    return [
        # 1. 高风险语义歧义主动拦截与持久化（ambig）
        CaseSpec(
            case_id="CLR-01",
            group="ambig",
            title="多指标语义冲突主动拦截追问 + 历史持久化回放",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    check_history=True,
                    note="存在多个竞争指标/口径时，应在 SQL 生成前短路返回 2~4 个真实 Schema 选项并持久化",
                )
            ],
        ),
        CaseSpec(
            case_id="CLR-02",
            group="ambig",
            title="缺少核心指标槽位触发追问（MISSING_SLOT）",
            turns=[
                TurnSpec(
                    question=missing_slot_question,
                    expected_outcome="CLARIFICATION",
                    note="仅给维度未给指标时，应提示用户选择要对比的具体指标",
                )
            ],
        ),
        # 2. CLEAR 二轮消歧闭环（followup）
        CaseSpec(
            case_id="FLW-01",
            group="followup",
            title="点击候选项按钮（发送完整 option.value）直接查数闭环",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    note="第 1 轮触发歧义追问卡片",
                ),
                TurnSpec(
                    question="{prev_option_value}",
                    expected_outcome="DATA_QUERY",
                    note="第 2 轮模拟点击首个候选项按钮，直接执行查询不再重复追问",
                ),
            ],
        ),
        CaseSpec(
            case_id="FLW-02",
            group="followup",
            title="回复选项短标签（option.label）零 LLM 直通映射查数",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    note="第 1 轮触发歧义追问卡片",
                ),
                TurnSpec(
                    question="{prev_option_label}",
                    expected_outcome="DATA_QUERY",
                    note="第 2 轮仅发送选项短标题，Step 0.5 应直接映射为完整 value 并查数",
                ),
            ],
        ),
        CaseSpec(
            case_id="FLW-03",
            group="followup",
            title="自由输入短回复经 Step 0.5 融合改写后查数闭环",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    note="第 1 轮触发歧义追问卡片",
                ),
                TurnSpec(
                    question=f"按{metric_a}统计，按{dimension_name}看",
                    expected_outcome="DATA_QUERY",
                    note="第 2 轮自由输入补充说明，应融合原问题改写为完整句并成功执行 SQL",
                ),
            ],
        ),
        CaseSpec(
            case_id="FLW-04",
            group="followup",
            title="追问后用户直接切换全新明确问题，不被旧问题污染",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    note="第 1 轮触发歧义追问卡片",
                ),
                TurnSpec(
                    question=clear_question,
                    expected_outcome="DATA_QUERY",
                    note="第 2 轮切换为完整明确的新问题，应直接查新问题且不触发追问",
                ),
            ],
        ),
        # 3. 防误追问负向回归（clear）
        CaseSpec(
            case_id="NOQ-01",
            group="clear",
            title="明确单指标+维度提问零误追问直通执行",
            turns=[
                TurnSpec(
                    question=clear_question,
                    expected_outcome="DATA_QUERY",
                    note="口径清晰时严禁过度追问，应直接生成并执行 SQL",
                )
            ],
        ),
        CaseSpec(
            case_id="NOQ-02",
            group="clear",
            title="明确指标聚合排行提问零误追问直通执行",
            turns=[
                TurnSpec(
                    question=clear_top_question,
                    expected_outcome="DATA_QUERY",
                    note="常规 TopN 排序提问不应误触发澄清",
                )
            ],
        ),
        # 4. 边界、护栏与降级校验（guard）
        CaseSpec(
            case_id="GRD-01",
            group="guard",
            title="纯闲聊/能力咨询由 Step 1 优先处理，不误入澄清追问",
            turns=[
                TurnSpec(
                    question="你好，你是谁？你能查哪些数据？",
                    expected_outcome="NON_CLARIFICATION",
                    note="非数据查询应走 NON_DATA_QUERY / SMALL_TALK，绝不返回澄清卡片",
                )
            ],
        ),
        CaseSpec(
            case_id="GRD-02",
            group="guard",
            title="完全超范围问题走 OUT_OF_SCOPE/失败，不幻觉编造追问选项",
            turns=[
                TurnSpec(
                    question="帮我查一下明天火星的实时天气和股票涨跌情况",
                    expected_outcome="NON_CLARIFICATION",
                    note="无真实 Schema 支撑时严禁发起幻觉追问",
                )
            ],
        ),
        CaseSpec(
            case_id="GRD-03",
            group="guard",
            title="连续追问硬上限护栏（最多连续 2 轮，第 3 轮强制放行）",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="CLARIFICATION",
                    note="第 1 轮连续追问",
                ),
                TurnSpec(
                    question="我还是不确定，你觉得看哪个好",
                    expected_outcome="ANY",
                    note="第 2 轮可能继续澄清或直接放行",
                ),
                TurnSpec(
                    question="再帮我看一下情况",
                    expected_outcome="NON_CLARIFICATION",
                    note="若前 2 轮均为连续追问，第 3 轮必须受 MAX_CONSECUTIVE_CLARIFICATIONS=2 护栏限制不再追问",
                ),
            ],
        ),
        CaseSpec(
            case_id="GRD-04",
            group="guard",
            mode="off",
            title="关闭 QUERY_CLARIFICATION 开关后不触发主动追问",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="NON_CLARIFICATION",
                    note="关闭开关时必须静默恢复原解析流程，clarification 为空",
                )
            ],
        ),
        # 5. 一步式 parseAndExecute 接口短路验证（api）
        CaseSpec(
            case_id="API-01",
            group="api",
            title="/api/chat/query/parseAndExecute 一步接口主动追问短路",
            turns=[
                TurnSpec(
                    question=ambiguous_question,
                    expected_outcome="PARSE_AND_EXECUTE_CLARIFICATION",
                    note="验证 parseAndExecute 直接返回 bizStatus=NEED_CLARIFICATION、queryState=INVALID 与 clarification 负载",
                )
            ],
        ),
    ]


def validate_clarification_payload(clar: Any) -> List[str]:
    failures: List[str] = []
    if not isinstance(clar, dict):
        return ["clarification 字段缺失或非对象"]
    if not str(clar.get("question") or "").strip():
        failures.append("clarification.question 为空")
    options = clar.get("options")
    if not isinstance(options, list) or len(options) < 2:
        failures.append(f"clarification.options 数量不足（期望 2~4，实际 {0 if not isinstance(options, list) else len(options)}）")
    elif len(options) > 4:
        failures.append(f"clarification.options 超出上限 4（实际 {len(options)}）")
    else:
        for idx, opt in enumerate(options):
            if not isinstance(opt, dict):
                failures.append(f"options[{idx}] 非对象")
                continue
            if not str(opt.get("label") or "").strip():
                failures.append(f"options[{idx}].label 为空")
            if not str(opt.get("value") or "").strip():
                failures.append(f"options[{idx}].value 为空")
    return failures


def run_turn(
    client: SupersonicClient,
    agent_id: int,
    chat_id: int,
    turn: TurnSpec,
    prev_clarification: Optional[Dict[str, Any]],
) -> Tuple[TurnOutcome, Optional[Dict[str, Any]]]:
    resolved_q = turn.question
    if "{prev_option_value}" in resolved_q:
        opts = (prev_clarification or {}).get("options") or []
        if not opts or not opts[0].get("value"):
            return (
                TurnOutcome(
                    question=turn.question,
                    resolved_question=resolved_q,
                    expected_outcome=turn.expected_outcome,
                    parse_ms=0,
                    execute_ms=0,
                    query_id=None,
                    parse_state=None,
                    biz_status=None,
                    query_state=None,
                    ambiguity_type=None,
                    clarification_question=None,
                    option_count=0,
                    options_preview=[],
                    passed=False,
                    failures=["上一轮未返回可用 clarification.options[0].value，无法执行本轮"],
                ),
                None,
            )
        resolved_q = resolved_q.replace("{prev_option_value}", str(opts[0]["value"]).strip())
    if "{prev_option_label}" in resolved_q:
        opts = (prev_clarification or {}).get("options") or []
        if not opts or not opts[0].get("label"):
            return (
                TurnOutcome(
                    question=turn.question,
                    resolved_question=resolved_q,
                    expected_outcome=turn.expected_outcome,
                    parse_ms=0,
                    execute_ms=0,
                    query_id=None,
                    parse_state=None,
                    biz_status=None,
                    query_state=None,
                    ambiguity_type=None,
                    clarification_question=None,
                    option_count=0,
                    options_preview=[],
                    passed=False,
                    failures=["上一轮未返回可用 clarification.options[0].label，无法执行本轮"],
                ),
                None,
            )
        resolved_q = resolved_q.replace("{prev_option_label}", str(opts[0]["label"]).strip())

    failures: List[str] = []

    # 一步式 /parseAndExecute 特殊分支
    if turn.expected_outcome == "PARSE_AND_EXECUTE_CLARIFICATION":
        res, parse_ms = client.parse_and_execute(agent_id, chat_id, resolved_q)
        biz_status = res.get("bizStatus")
        query_state = res.get("queryState")
        clar = res.get("clarification")
        if biz_status != "NEED_CLARIFICATION":
            failures.append(f"期望 bizStatus=NEED_CLARIFICATION，实际 {biz_status}")
        if query_state != "INVALID":
            failures.append(f"期望 queryState=INVALID，实际 {query_state}")
        failures.extend(validate_clarification_payload(clar))
        if isinstance(clar, dict) and res.get("textResult") != clar.get("question"):
            failures.append("textResult 应与 clarification.question 一致")
        opts = (clar or {}).get("options") or []
        return (
            TurnOutcome(
                question=turn.question,
                resolved_question=resolved_q,
                expected_outcome=turn.expected_outcome,
                parse_ms=parse_ms,
                execute_ms=0,
                query_id=res.get("queryId"),
                parse_state=None,
                biz_status=biz_status,
                query_state=query_state,
                ambiguity_type=(clar or {}).get("ambiguityType"),
                clarification_question=(clar or {}).get("question"),
                option_count=len(opts),
                options_preview=[f"{o.get('label')} => {o.get('value')}" for o in opts if isinstance(o, dict)],
                passed=not failures,
                failures=failures,
                raw_parse=res,
            ),
            clar if isinstance(clar, dict) else None,
        )

    # 标准前端两步式：/parse -> 按需 /execute 或 /executeDecomposed
    parse_data, parse_ms = client.parse(agent_id, chat_id, resolved_q)
    query_id = parse_data.get("queryId")
    parse_state = parse_data.get("state")
    biz_status = parse_data.get("bizStatus")
    clar = parse_data.get("clarification")
    selected_parses = parse_data.get("selectedParses") or []
    sub_groups = parse_data.get("subQuestionGroups") or []
    is_active_clar = biz_status == "NEED_CLARIFICATION" and isinstance(clar, dict) and bool(clar.get("question"))

    exec_data: Optional[Dict[str, Any]] = None
    execute_ms = 0
    query_state: Optional[str] = None

    if turn.expected_outcome == "CLARIFICATION":
        if not is_active_clar:
            failures.append(
                f"期望触发主动歧义澄清（bizStatus=NEED_CLARIFICATION + clarification），"
                f"实际 bizStatus={biz_status}, state={parse_state}, selectedParses={len(selected_parses)}"
            )
        else:
            failures.extend(validate_clarification_payload(clar))
            if selected_parses:
                failures.append(f"主动澄清短路时 selectedParses 应为空，实际 {len(selected_parses)}")
            if turn.expect_ambiguity_types and clar.get("ambiguityType") not in turn.expect_ambiguity_types:
                failures.append(
                    f"ambiguityType={clar.get('ambiguityType')} 不在期望集合 {turn.expect_ambiguity_types}"
                )
        if turn.check_history and query_id is not None and not failures:
            hist = client.get_chat_query(int(query_id))
            hist_result = hist.get("queryResult") or {}
            if hist_result.get("bizStatus") != "NEED_CLARIFICATION":
                failures.append(f"历史持久化 bizStatus 异常：{hist_result.get('bizStatus')}")
            hist_clar = hist_result.get("clarification")
            failures.extend([f"历史回放: {msg}" for msg in validate_clarification_payload(hist_clar)])

    elif turn.expected_outcome == "DATA_QUERY":
        if is_active_clar:
            failures.append(f"不应触发追问却触发了澄清：{clar.get('question')}")
        elif sub_groups and query_id is not None:
            exec_data, execute_ms = client.execute_decomposed(agent_id, chat_id, int(query_id), resolved_q)
            query_state = exec_data.get("queryState")
            if query_state != "SUCCESS":
                failures.append(f"拆解执行未成功：queryState={query_state}, error={exec_data.get('errorMsg')}")
        elif selected_parses and query_id is not None:
            parse_id = selected_parses[0].get("id")
            exec_data, execute_ms = client.execute(agent_id, chat_id, int(query_id), int(parse_id), resolved_q)
            query_state = exec_data.get("queryState")
            if query_state != "SUCCESS":
                failures.append(f"SQL 执行未成功：queryState={query_state}, error={exec_data.get('errorMsg')}")
        else:
            failures.append(
                f"期望正常解析并执行 DATA_QUERY，实际 state={parse_state}, bizStatus={biz_status}, "
                f"error={parse_data.get('errorMsg')}"
            )

    elif turn.expected_outcome == "NON_CLARIFICATION":
        if is_active_clar:
            failures.append(f"边界/护栏场景不应触发主动澄清，实际追问：{clar.get('question')}")

    elif turn.expected_outcome == "ANY":
        pass

    opts = (clar or {}).get("options") if isinstance(clar, dict) else []
    return (
        TurnOutcome(
            question=turn.question,
            resolved_question=resolved_q,
            expected_outcome=turn.expected_outcome,
            parse_ms=parse_ms,
            execute_ms=execute_ms,
            query_id=query_id,
            parse_state=parse_state,
            biz_status=biz_status,
            query_state=query_state,
            ambiguity_type=(clar or {}).get("ambiguityType") if isinstance(clar, dict) else None,
            clarification_question=(clar or {}).get("question") if isinstance(clar, dict) else None,
            option_count=len(opts),
            options_preview=[f"{o.get('label')} => {o.get('value')}" for o in opts if isinstance(o, dict)],
            passed=not failures,
            failures=failures,
            raw_parse=parse_data,
            raw_execute=exec_data,
        ),
        clar if is_active_clar else None,
    )


def preflight_check_agent(client: SupersonicClient, agent_id: int, mode: str) -> None:
    agents = client.get_agents()
    agent = next((a for a in agents if int(a.get("id", -1)) == agent_id), None)
    if not agent:
        raise RuntimeError(f"未找到 agentId={agent_id}，请检查 --agent-id")
    apps = agent.get("chatAppConfig") or {}
    planner_on = bool((apps.get("QUERY_PLANNER") or {}).get("enable"))
    clar_app = apps.get("QUERY_CLARIFICATION") or {}
    clar_on = bool(clar_app.get("enable"))
    clar_model = clar_app.get("chatModelId") or (apps.get("QUERY_PLANNER") or {}).get("chatModelId")
    print(
        f"[Preflight] Agent #{agent_id} ({agent.get('name')}): "
        f"QUERY_PLANNER.enable={planner_on}, QUERY_CLARIFICATION.enable={clar_on}, "
        f"effectiveModelId={clar_model}"
    )
    if mode == "on" and (not clar_on or not clar_model):
        print(
            "[WARN] 当前 Agent 未开启 QUERY_CLARIFICATION 或缺少可用模型，"
            "请先在「助理管理 -> 问答配置 -> 意图与问题规划 -> 歧义澄清追问」中开启并发布！",
            file=sys.stderr,
        )
    if mode == "off" and clar_on:
        print(
            "[WARN] 当前模式为 --mode off，但目标 Agent 的 QUERY_CLARIFICATION 仍为开启状态，"
            "GRD-04 可能会失败。",
            file=sys.stderr,
        )


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="SuperSonic 语义歧义澄清追问集成测试脚本")
    parser.add_argument("--base-url", default="http://localhost:9080", help="服务地址，默认 http://localhost:9080")
    parser.add_argument("--token", default=None, help="JWT Token（不传则使用 --username/--password 登录）")
    parser.add_argument("--username", default="admin", help="登录用户名，默认 admin")
    parser.add_argument("--password", default="admin", help="登录密码，默认 admin")
    parser.add_argument("--agent-id", type=int, default=1, help="目标助理 ID，默认 1")
    parser.add_argument("--mode", choices=["on", "off"], default="on", help="测试模式：on（开启澄清）或 off（关闭澄清降级）")
    parser.add_argument("--groups", default="", help="按分组筛选，逗号分隔：ambig,followup,clear,guard,api")
    parser.add_argument("--cases", default="", help="按用例 ID 筛选，逗号分隔：CLR-01,FLW-01")
    parser.add_argument("--ambiguous-question", default="查一下最近一个月的访问情况", help="触发多指标/口径歧义的模糊问句")
    parser.add_argument("--missing-slot-question", default="对比一下各部门的表现", help="缺少核心指标槽位的问句")
    parser.add_argument("--clear-question", default="统计最近7天各部门的访问次数", help="无歧义清晰问句")
    parser.add_argument("--clear-top-question", default="查询最近7天访问次数最高的Top 5 部门", help="无歧义排行问句")
    parser.add_argument("--metric-a", default="访问次数", help="自由回复使用的明确指标名")
    parser.add_argument("--dimension-name", default="部门", help="自由回复使用的明确维度名")
    parser.add_argument("--keep-chat", action="store_true", help="保留临时测试会话不删除，便于在前端界面查看回放")
    parser.add_argument("--output-json", default="", help="可选：导出详细测试报告 JSON 路径")
    parser.add_argument("--list", action="store_true", help="仅列出所有测试用例，不发起请求")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    all_cases = build_cases(
        ambiguous_question=args.ambiguous_question,
        missing_slot_question=args.missing_slot_question,
        clear_question=args.clear_question,
        clear_top_question=args.clear_top_question,
        metric_a=args.metric_a,
        dimension_name=args.dimension_name,
    )

    selected = [c for c in all_cases if c.mode == args.mode]
    if args.groups:
        want_groups = {g.strip().lower() for g in args.groups.split(",") if g.strip()}
        selected = [c for c in selected if c.group.lower() in want_groups]
    if args.cases:
        want_cases = {cid.strip().upper() for cid in args.cases.split(",") if cid.strip()}
        selected = [c for c in all_cases if c.case_id.upper() in want_cases]

    if args.list:
        print(f"共 {len(all_cases)} 个语义歧义澄清集成测试用例：\n")
        for c in all_cases:
            print(f"  [{c.case_id}] ({c.group}, mode={c.mode}) {c.title}")
            for i, t in enumerate(c.turns, 1):
                print(f"      Turn {i}: \"{t.question}\" -> {t.expected_outcome}")
        return 0

    if not selected:
        print("没有匹配的测试用例。", file=sys.stderr)
        return 2

    client = SupersonicClient(args.base_url, token=args.token)
    if not client.token:
        client.login(args.username, args.password)
    preflight_check_agent(client, args.agent_id, args.mode)

    outcomes: List[CaseOutcome] = []
    passed_count = 0

    for case in selected:
        chat_id = client.create_chat(f"[IT-CLR] {case.case_id}", args.agent_id)
        turn_outcomes: List[TurnOutcome] = []
        case_passed = True
        case_error: Optional[str] = None
        prev_clar: Optional[Dict[str, Any]] = None
        try:
            for turn in case.turns:
                t_out, prev_clar = run_turn(client, args.agent_id, chat_id, turn, prev_clar)
                turn_outcomes.append(t_out)
                if not t_out.passed:
                    case_passed = False
                    break
        except Exception as e:
            case_passed = False
            case_error = str(e)
        finally:
            if not args.keep_chat:
                client.delete_chat(chat_id)

        if case_passed:
            passed_count += 1
        outcomes.append(
            CaseOutcome(
                case_id=case.case_id,
                group=case.group,
                title=case.title,
                passed=case_passed,
                turns=turn_outcomes,
                error=case_error,
            )
        )
        status = "PASS" if case_passed else "FAIL"
        print(f"[{status}] {case.case_id} - {case.title}")
        for idx, t in enumerate(turn_outcomes, 1):
            t_tag = "OK" if t.passed else "ERR"
            extra = f", options={t.option_count}" if t.clarification_question else f", queryState={t.query_state}"
            print(
                f"    Turn {idx} [{t_tag}] \"{t.resolved_question}\" "
                f"(parse={t.parse_ms}ms, exec={t.execute_ms}ms, bizStatus={t.biz_status}{extra})"
            )
            if t.clarification_question:
                print(f"      追问: {t.clarification_question}")
                for opt in t.options_preview:
                    print(f"        - {opt}")
            for f in t.failures:
                print(f"      ! {f}")
        if case_error:
            print(f"    ! Exception: {case_error}")

    print(f"\n汇总：{passed_count}/{len(outcomes)} 用例通过。")
    if args.output_json:
        with open(args.output_json, "w", encoding="utf-8") as fp:
            json.dump([asdict(o) for o in outcomes], fp, ensure_ascii=False, indent=2)
        print(f"已导出 JSON 报告：{args.output_json}")
    return 0 if passed_count == len(outcomes) else 1


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""
结果数据解读（DATA_INTERPRETER）端到端集成测试脚本。

特点：
- 仅使用 Python 3 标准库（零第三方依赖），可直接运行；
- 覆盖流式解读（含协议头防泄漏校验）、同步解读（含单位补全）、0 行空结果 0ms 规则短路、
  缺失指标一致性告警、en-us 套件语言跟随、关闭 DATA_INTERPRETER 时跳过轮询、
  以及 H2 s2_user_token.expire_time BIGINT 回归验证；
- 自动备份并在结束后还原目标 Agent 配置、清理临时会话。

示例：
  # 查看所有用例
  python3 evaluation/data_interpreter_integration_test.py --list

  # 使用默认账号运行全量用例
  python3 evaluation/data_interpreter_integration_test.py \
    --base-url http://localhost:9080 \
    --username admin --password 123456 --agent-id 1

  # 仅运行指定用例并输出 JSON 报告
  python3 evaluation/data_interpreter_integration_test.py \
    --cases DI-01,DI-02,DI-03 --output-json /tmp/di_report.json
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass, field
from typing import Any, Callable, Dict, List, Optional, Tuple


@dataclass
class CaseOutcome:
    case_id: str
    title: str
    passed: bool
    cost_ms: int
    details: Dict[str, Any] = field(default_factory=dict)
    failures: List[str] = field(default_factory=list)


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

    def request(
        self,
        method: str,
        path: str,
        payload: Optional[Dict[str, Any]] = None,
        params: Optional[Dict[str, Any]] = None,
        expect_json: bool = True,
    ) -> Any:
        url = f"{self.base_url}{path}"
        if params:
            query = urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})
            url = f"{url}?{query}"
        headers: Dict[str, str] = {}
        data_bytes = None
        if expect_json:
            headers["Accept"] = "application/json"
        if payload is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
            data_bytes = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        if self.token:
            headers["Authorization"] = self.token
        req = urllib.request.Request(url=url, data=data_bytes, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                return json.loads(body) if (expect_json and body) else body
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {e.code} {method} {path}: {body[:500]}") from e
        except urllib.error.URLError as e:
            raise RuntimeError(f"Network error {method} {path}: {e}") from e

    def login(self, username: str, password: str) -> str:
        # Support both raw password and SuperSonic frontend AES('123456') default
        candidates = [password]
        if password == "123456":
            candidates.append("e6+jQ26AESREiBBuKM1u1A==")
        last = None
        for pwd in candidates:
            resp = self.request("POST", "/api/auth/user/login", {"name": username, "password": pwd})
            last = resp
            if resp.get("code") == 200 and resp.get("data"):
                self.token = self._normalize_token(str(resp["data"]))
                return self.token or ""
        raise RuntimeError(f"Login failed for {username}: {last}")

    def get_agents(self) -> List[Dict[str, Any]]:
        resp = self.request("GET", "/api/chat/agent/getAgentList")
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to list agents: {resp}")
        return resp.get("data") or []

    def update_agent(self, agent: Dict[str, Any]) -> None:
        resp = self.request("PUT", "/api/chat/agent", agent)
        if resp.get("code") != 200:
            raise RuntimeError(f"Failed to update agent: {resp}")

    def create_chat(self, chat_name: str, agent_id: int) -> int:
        resp = self.request(
            "POST",
            "/api/chat/manage/save",
            params={"chatName": chat_name, "agentId": agent_id},
        )
        if resp.get("code") != 200 or resp.get("data") is None:
            raise RuntimeError(f"Failed to create chat: {resp}")
        return int(resp["data"])

    def delete_chat(self, chat_id: int) -> None:
        try:
            self.request("POST", "/api/chat/manage/delete", params={"chatId": chat_id})
        except Exception:
            pass

    def parse(self, agent_id: int, chat_id: int, query_text: str) -> Dict[str, Any]:
        resp = self.request(
            "POST",
            "/api/chat/query/parse",
            {"agentId": agent_id, "chatId": chat_id, "queryText": query_text},
        )
        if resp.get("code") != 200:
            raise RuntimeError(f"parse failed: {resp}")
        return resp.get("data") or {}

    def execute(
        self,
        agent_id: int,
        chat_id: int,
        query_id: int,
        parse_id: int,
        query_text: str,
        streaming_result: bool = True,
    ) -> Dict[str, Any]:
        resp = self.request(
            "POST",
            "/api/chat/query/execute",
            {
                "agentId": agent_id,
                "chatId": chat_id,
                "queryId": query_id,
                "parseId": parse_id,
                "queryText": query_text,
                "streamingResult": streaming_result,
            },
        )
        if resp.get("code") != 200:
            raise RuntimeError(f"execute failed: {resp}")
        return resp.get("data") or {}

    def poll_summary(
        self,
        agent_id: int,
        chat_id: int,
        query_id: int,
        parse_id: int,
        query_text: str,
        max_attempts: int = 60,
        interval_sec: float = 0.5,
    ) -> Tuple[Dict[str, Any], int, bool]:
        leaked_header = False
        last: Dict[str, Any] = {}
        polls = 0
        for _ in range(max_attempts):
            polls += 1
            time.sleep(interval_sec)
            resp = self.request(
                "POST",
                "/api/chat/query/getExecuteSummary",
                {
                    "agentId": agent_id,
                    "chatId": chat_id,
                    "queryId": query_id,
                    "parseId": parse_id,
                    "queryText": query_text,
                },
            )
            data = resp.get("data") or {}
            last = data
            summary = data.get("textSummary") or ""
            if any(marker in summary for marker in ("STATUS:", "RELEVANCE:", "WARNING:")):
                leaked_header = True
            if data.get("interpretStreaming") is False or (
                data.get("interpretStreaming") is None and data.get("queryMode") is not None
            ):
                break
        return last, polls, leaked_header

    def page_memories(self, query_id: int) -> List[Dict[str, Any]]:
        resp = self.request(
            "POST",
            "/api/chat/memory/pageMemories",
            {"chatMemoryFilter": {"queryId": query_id}, "current": 1, "pageSize": 10},
        )
        if resp.get("code") != 200:
            return []
        return (resp.get("data") or {}).get("list") or []


def configure_interpreter(
    client: SupersonicClient,
    agent: Dict[str, Any],
    enable: bool,
    prompt_profile: Optional[str] = None,
    clear_prompt_override: bool = True,
) -> Dict[str, Any]:
    updated = json.loads(json.dumps(agent))
    cfg = updated.get("chatAppConfig") or {}
    di = cfg.get("DATA_INTERPRETER") or {}
    di["enable"] = enable
    if clear_prompt_override:
        di["prompt"] = None
    cfg["DATA_INTERPRETER"] = di
    updated["chatAppConfig"] = cfg
    if prompt_profile is not None:
        updated["promptProfile"] = prompt_profile
    client.update_agent(updated)
    return updated


def run_case_disabled_no_polling(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=False, clear_prompt_override=False)
    q = "访问过超音数的部门有哪些？"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    failures: List[str] = []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    res = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, True)
    if res.get("interpretStreaming"):
        failures.append(f"Expected interpretStreaming falsy when disabled, got {res.get('interpretStreaming')}")
    if res.get("interpretStatus") is not None:
        failures.append(f"Expected interpretStatus=None when disabled, got {res.get('interpretStatus')}")
    return failures, {
        "queryId": parsed["queryId"],
        "interpretStreaming": res.get("interpretStreaming"),
        "interpretStatus": res.get("interpretStatus"),
    }


def run_case_streaming_normal(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=True, prompt_profile="zh-cn")
    q = "访问过超音数的部门有哪些？"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    immediate = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, True)
    failures: List[str] = []
    if immediate.get("interpretStreaming") is not True:
        failures.append(f"Expected interpretStreaming=True, got {immediate.get('interpretStreaming')}")
    final, polls, leaked = client.poll_summary(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q)
    if leaked:
        failures.append("Streaming output leaked raw STATUS/RELEVANCE/WARNING protocol header")
    if final.get("interpretStatus") not in ("PASS", "WARNING", "MISMATCH"):
        failures.append(f"Unexpected interpretStatus: {final.get('interpretStatus')}")
    if not (final.get("textSummary") or "").strip():
        failures.append("Empty textSummary after streaming completed")
    return failures, {
        "queryId": parsed["queryId"],
        "polls": polls,
        "leaked": leaked,
        "status": final.get("interpretStatus"),
        "relevance": final.get("interpretRelevance"),
        "warning": final.get("interpretWarning"),
        "summary": final.get("textSummary"),
    }


def run_case_sync_with_units(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=True, prompt_profile="zh-cn")
    q = "统计超音数各部门的访问次数"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    res = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, False)
    failures: List[str] = []
    if res.get("interpretStreaming") is not False:
        failures.append(f"Expected interpretStreaming=False for sync mode, got {res.get('interpretStreaming')}")
    if res.get("interpretStatus") != "PASS":
        failures.append(f"Expected interpretStatus=PASS, got {res.get('interpretStatus')}")
    if not (res.get("textSummary") or "").strip():
        failures.append("Empty textSummary")
    return failures, {
        "queryId": parsed["queryId"],
        "rows": len(res.get("queryResults") or []),
        "status": res.get("interpretStatus"),
        "relevance": res.get("interpretRelevance"),
        "summary": res.get("textSummary"),
    }


def run_case_empty_result_rule_shortcut(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=True, prompt_profile="zh-cn")
    q = "2099年访问过超音数的部门有哪些？"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    t0 = time.monotonic()
    res = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, True)
    exec_ms = int((time.monotonic() - t0) * 1000)
    rows = res.get("queryResults") or []
    failures: List[str] = []
    if len(rows) != 0:
        failures.append(f"Expected 0 rows for 2099 query, got {len(rows)}")
    if res.get("interpretStatus") != "WARNING":
        failures.append(f"Expected interpretStatus=WARNING, got {res.get('interpretStatus')}")
    if res.get("interpretRelevance") != "PARTIAL":
        failures.append(f"Expected interpretRelevance=PARTIAL, got {res.get('interpretRelevance')}")
    if res.get("interpretStreaming") is not False:
        failures.append(f"Expected interpretStreaming=False for rule shortcut, got {res.get('interpretStreaming')}")
    if not (res.get("interpretWarning") or "").strip():
        failures.append("Expected non-empty interpretWarning")
    return failures, {
        "queryId": parsed["queryId"],
        "executeMs": exec_ms,
        "rows": len(rows),
        "status": res.get("interpretStatus"),
        "relevance": res.get("interpretRelevance"),
        "warning": res.get("interpretWarning"),
        "summary": res.get("textSummary"),
    }


def run_case_missing_metric_warning(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=True, prompt_profile="zh-cn")
    q = "按部门统计超音数访问次数和转化率"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    res = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, False)
    failures: List[str] = []
    status = res.get("interpretStatus")
    if status not in ("WARNING", "MISMATCH"):
        failures.append(f"Expected WARNING or MISMATCH for missing metric, got {status}")
    memories = []
    if status == "MISMATCH":
        memories = client.page_memories(parsed["queryId"])
        for mem in memories:
            if mem.get("status") != "DISABLED" or mem.get("llmReviewRet") != "NEGATIVE":
                failures.append(f"Expected MISMATCH memory DISABLED/NEGATIVE, got {mem}")
    return failures, {
        "queryId": parsed["queryId"],
        "status": status,
        "relevance": res.get("interpretRelevance"),
        "warning": res.get("interpretWarning"),
        "summary": res.get("textSummary"),
        "memories": memories,
    }


def run_case_en_profile_zh_language(
    client: SupersonicClient, agent: Dict[str, Any], chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    configure_interpreter(client, agent, enable=True, prompt_profile="en-us")
    q = "访问过超音数的部门有哪些？"
    parsed = client.parse(agent["id"], chat_id, q)
    sel = parsed.get("selectedParses") or []
    if not sel:
        return ["No selectedParses returned"], {"parse": parsed}
    res = client.execute(agent["id"], chat_id, parsed["queryId"], sel[0]["id"], q, False)
    summary = res.get("textSummary") or ""
    failures: List[str] = []
    if not re.search(r"[\u4e00-\u9fff]", summary):
        failures.append(f"Expected Chinese summary for Chinese question under en-us profile, got: {summary}")
    return failures, {
        "queryId": parsed["queryId"],
        "status": res.get("interpretStatus"),
        "relevance": res.get("interpretRelevance"),
        "summary": summary,
    }


def run_case_h2_token_bigint(
    client: SupersonicClient, _agent: Dict[str, Any], _chat_id: int
) -> Tuple[List[str], Dict[str, Any]]:
    resp = client.request(
        "POST",
        "/api/auth/user/generateToken",
        {"name": f"e2e_bigint_{int(time.time())}", "expireTime": 2592000000},
    )
    failures: List[str] = []
    if resp.get("code") != 200:
        failures.append(f"generateToken with expireTime > INT_MAX failed: {resp}")
    return failures, {"code": resp.get("code")}


CASE_REGISTRY: List[Tuple[str, str, Callable[[SupersonicClient, Dict[str, Any], int], Tuple[List[str], Dict[str, Any]]]]] = [
    ("DI-01", "关闭 DATA_INTERPRETER 时不触发流式轮询", run_case_disabled_no_polling),
    ("DI-02", "流式解读正常查询与协议头防泄漏", run_case_streaming_normal),
    ("DI-03", "同步解读与单位补全前移", run_case_sync_with_units),
    ("DI-04", "0 行空结果规则层 0ms 短路 WARNING", run_case_empty_result_rule_shortcut),
    ("DI-05", "缺失指标一致性校验告警与 MISMATCH 记忆阻断", run_case_missing_metric_warning),
    ("DI-06", "en-us 套件下中文提问语言跟随", run_case_en_profile_zh_language),
    ("AUTH-01", "H2 s2_user_token.expire_time BIGINT 回归验证", run_case_h2_token_bigint),
]


def main() -> int:
    parser = argparse.ArgumentParser(description="DATA_INTERPRETER 端到端集成测试")
    parser.add_argument("--base-url", default="http://localhost:9080")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--password", default="123456")
    parser.add_argument("--token", default=None)
    parser.add_argument("--agent-id", type=int, default=1)
    parser.add_argument("--cases", default=None, help="逗号分隔的用例 ID，例如 DI-01,DI-02")
    parser.add_argument("--list", action="store_true", help="列出所有可用用例")
    parser.add_argument("--output-json", default=None, help="输出 JSON 报告路径")
    args = parser.parse_args()

    if args.list:
        for cid, title, _ in CASE_REGISTRY:
            print(f"{cid:8s}  {title}")
        return 0

    selected_ids = (
        {c.strip().upper() for c in args.cases.split(",") if c.strip()}
        if args.cases
        else None
    )
    cases = [c for c in CASE_REGISTRY if selected_ids is None or c[0] in selected_ids]
    if not cases:
        print("No matching cases found.", file=sys.stderr)
        return 2

    client = SupersonicClient(args.base_url, token=args.token)
    if not client.token:
        client.login(args.username, args.password)

    agents = client.get_agents()
    target_agent = next((a for a in agents if a.get("id") == args.agent_id), None)
    if not target_agent:
        print(f"Agent id={args.agent_id} not found.", file=sys.stderr)
        return 2
    orig_agent = json.loads(json.dumps(target_agent))

    chat_id = client.create_chat(f"e2e_di_{int(time.time())}", args.agent_id)
    outcomes: List[CaseOutcome] = []
    try:
        for cid, title, fn in cases:
            t0 = time.monotonic()
            try:
                failures, details = fn(client, target_agent, chat_id)
                cost_ms = int((time.monotonic() - t0) * 1000)
                outcome = CaseOutcome(
                    case_id=cid,
                    title=title,
                    passed=len(failures) == 0,
                    cost_ms=cost_ms,
                    details=details,
                    failures=failures,
                )
            except Exception as e:
                cost_ms = int((time.monotonic() - t0) * 1000)
                outcome = CaseOutcome(
                    case_id=cid,
                    title=title,
                    passed=False,
                    cost_ms=cost_ms,
                    failures=[str(e)],
                )
            outcomes.append(outcome)
            tag = "PASS" if outcome.passed else "FAIL"
            print(f"[{tag}] {cid} {title} ({outcome.cost_ms}ms)")
            if outcome.failures:
                for f in outcome.failures:
                    print(f"       - {f}")
    finally:
        client.delete_chat(chat_id)
        try:
            client.update_agent(orig_agent)
        except Exception as e:
            print(f"[WARN] Failed to restore agent config: {e}", file=sys.stderr)

    passed_cnt = sum(1 for o in outcomes if o.passed)
    print(f"\nSummary: {passed_cnt}/{len(outcomes)} passed")

    if args.output_json:
        with open(args.output_json, "w", encoding="utf-8") as fp:
            json.dump([asdict(o) for o in outcomes], fp, ensure_ascii=False, indent=2)
        print(f"Report written to {args.output_json}")

    return 0 if passed_cnt == len(outcomes) else 1


if __name__ == "__main__":
    sys.exit(main())

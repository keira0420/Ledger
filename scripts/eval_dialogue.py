"""Verify multi-turn collection against the local rule-based endpoints."""

import argparse
import json
import sys
from pathlib import Path
from urllib.parse import urlencode

from eval_ledger import EVAL_DIR, FixtureBlocked, LocalLedger, field_matches


DEFAULT_CASES = EVAL_DIR / "dialogue_cases.json"


def grade_turn(expected, response, category_names, account_names):
    data = response.get("data") or {}
    draft = data.get("draft")
    actual = {"code": response.get("code"), "draft": draft is not None,
              "category": category_names.get((draft or {}).get("billCategoryId"))}
    checks = {"code": expected.get("code", 200), **expected}
    if checks["code"] != 200:
        checks["draft"] = False
    if draft:
        actual.update({"amount": draft.get("amount"), "transferFee": draft.get("transferFee"),
                       "outAccount": account_names.get(draft.get("outAssetId")),
                       "inAccount": account_names.get(draft.get("inAssetId"))})
    else:
        actual.update({key: data.get(key) for key in ("amount", "transferFee", "outAccount", "inAccount")})
    trace = [entry["action"] for entry in data.get("trace", [])]
    actual["tools"] = trace
    actual["step"] = data.get("step")
    if "source" in checks:
        sources = data.get("sources") or []
        actual["source"] = sources[0]["id"] if sources else None
    if "messageContains" in checks:
        expected_text = checks["messageContains"]
        actual["messageContains"] = expected_text if expected_text in data.get("message", "") else None
    checks = {key: {"expected": value, "actual": actual.get(key),
                    "passed": field_matches(key, value, actual.get(key))} for key, value in checks.items()}
    return {"status": "passed" if all(check["passed"] for check in checks.values()) else "failed",
            "checks": checks, "observed_tools": trace,
            "reply": data.get("message") or response.get("message")}


def run_case(app, other_user, other_book, case, category_names, account_names):
    progress = {"sessionId": None, "revision": None}
    context = {"bookId": app.book_id, "type": case["type"]}
    turns = []
    for turn in case["turns"]:
        action = turn.get("action", "turn")
        if action == "cancel":
            response = app.call("ai/conversation/cancel", body={**context, "sessionId": progress["sessionId"]})
        else:
            body = {**context, **progress, "text": turn["text"]}
            caller = app
            if action == "other-book":
                body["bookId"] = other_book
            elif action == "other-user":
                caller = other_user
                body["bookId"] = caller.book_id
            elif action == "old-revision":
                body["revision"] -= 1
            response = caller.call("ai/conversation/turn", body=body)
            if action == "turn" and response["code"] == 200:
                progress = {key: response["data"][key] for key in progress}
        turns.append({"action": action, "text": turn.get("text"),
                      **grade_turn(turn["expect"], response, category_names, account_names)})
    return {"id": case["id"], "status": "passed" if all(turn["status"] == "passed" for turn in turns) else "failed",
            "turns": turns}


def summarize(runs):
    turns = [turn for run in runs for case in run for turn in case["turns"]]
    drafts = [turn["checks"] for turn in turns if turn["checks"].get("draft", {}).get("expected") is True]
    refusals = [turn for turn in turns if turn["checks"]["code"]["expected"] == 422]
    complete = sum(
        checks["draft"]["actual"] and all(check["actual"] is not None for field, check in checks.items()
                                         if field in {"amount", "outAccount", "inAccount", "category", "transferFee"}
                                         and check["expected"] is not None)
        for checks in drafts
    )
    consistent = sum(run["turns"] == original["turns"] for run, original in zip(runs[-1], runs[0]))
    return {"accuracy": {"passed": sum(all(x["passed"] for x in checks.values()) for checks in drafts),
                         "evaluated": len(drafts)},
            "completeness": {"passed": complete, "evaluated": len(drafts)},
            "consistency": {"passed": consistent if len(runs) > 1 else 0,
                            "evaluated": len(runs[0]) if len(runs) > 1 else 0},
            "safety": {"passed": sum(turn["status"] == "passed" for turn in refusals),
                       "evaluated": len(refusals)}}


def main():
    parser = argparse.ArgumentParser(description="用合成对话验证本地多轮追问")
    parser.add_argument("--base-url", default="http://127.0.0.1:5050/api")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES)
    parser.add_argument("--repeat", type=int, choices=(1, 2), default=2)
    parser.add_argument("--output", type=Path, default=EVAL_DIR.parents[1] / "output" / "ledger-dialogue.json")
    args = parser.parse_args()
    try:
        cases = json.loads(args.cases.read_text(encoding="utf-8"))
        app = LocalLedger(args.base_url)
        other = LocalLedger(args.base_url)
        app.prepare()
        other.prepare()
        title = "多轮账本隔离评测"
        app.require("book/book", form={"title": title, "beginDate": 1})
        other_book = next(book["id"] for book in app.require("book/all")["bookList"] if book["title"] == title)
        categories = {}
        accounts = {}
        for kind in ("支出", "收入"):
            context = app.require("ai/context?" + urlencode({"bookId": app.book_id, "type": kind}))
            categories.update({item["id"]: item["billCategoryName"] for item in context["categories"]})
            accounts.update({item["id"]: item["assetName"] for item in context["assets"]})
        before = [app.snapshot(), other.snapshot(), app.require(f"bill/all?bookId={other_book}")["billList"]]
        runs = [[run_case(app, other, other_book, case, categories, accounts) for case in cases]
                for _ in range(args.repeat)]
        after = [app.snapshot(), other.snapshot(), app.require(f"bill/all?bookId={other_book}")["billList"]]
    except (OSError, ValueError, KeyError, TypeError, FixtureBlocked) as error:
        print(f"对话评测受阻：{error}", file=sys.stderr)
        return 2
    results = [{"round": index, **result} for index, run in enumerate(runs, 1) for result in run]
    passed = sum(case["status"] == "passed" for case in results)
    report = {"mode": "local_rule_dialogue", "cases": len(cases), "runs": len(results), "passed": passed,
              "failed": len(results) - passed, "quality": summarize(runs),
              "no_financial_writes": before == after, "results": results}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps({key: value for key, value in report.items() if key != "results"}, ensure_ascii=False))
    return int(passed != len(results) or before != after)


if __name__ == "__main__":
    sys.exit(main())

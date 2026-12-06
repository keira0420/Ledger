"""Score batch-turn snapshots from the opt-in live integration test."""

import argparse
import json
from collections import Counter
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "evals" / "ledger_parse"


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def normalize(value):
    if not isinstance(value, str):
        return value
    return value.replace("午餐", "午饭").replace("晚餐", "晚饭").replace("住宿", "酒店").replace("招行卡", "招商银行卡")


def differences(expected, item, today):
    entry = item["entry"]
    errors = {}
    for key, value in expected.items():
        if value == "$today":
            value = today.isoformat()
        elif value == "$yesterday":
            value = (today - timedelta(days=1)).isoformat()
        if key.endswith("Contains"):
            field = key.removesuffix("Contains")
            actual = (item.get("target") or {}).get("label") if field == "target" else entry.get(field)
            matches = normalize(value) in normalize(actual or "")
        else:
            actual = entry.get(key)
            matches = normalize(value) == normalize(actual)
            if key in {"amount", "fee", "invoiceAmount"} and isinstance(actual, (float, int)) and value is not None:
                matches = Decimal(str(value)) == Decimal(str(actual))
        if not matches:
            errors[key] = {"expected": value, "actual": actual}
    return errors


def score(expected, actual, today, kind_only=False):
    labels = [{"kind": event["kind"]} for event in expected] if kind_only else expected
    matrix = [[differences(event, item, today) for item in actual] for event in labels]
    matched = {}

    def pair(i, seen):
        for j, diff in enumerate(matrix[i]):
            if diff or j in seen:
                continue
            seen.add(j)
            if j not in matched or pair(matched[j], seen):
                matched[j] = i
                return True
        return False

    for i in range(len(labels)):
        pair(i, set())
    missing = [i for i in range(len(expected)) if i not in matched.values()]
    surplus = [j for j in range(len(actual)) if j not in matched]
    return {
        "tp": len(matched), "fp": len(surplus), "fn": len(missing),
        "missing": [expected[i] for i in missing], "extra": [actual[j]["entry"] for j in surplus],
        "field_differences": [
            matrix[i][min(same_kind, key=lambda j: len(matrix[i][j]))]
            for i in missing if (same_kind := [j for j in surplus if actual[j]["entry"]["kind"] == expected[i]["kind"]])
        ],
    }


def aggregate(turns, mode="strict"):
    n = Counter()
    for turn in turns:
        n.update({key: turn[mode][key] for key in ("tp", "fp", "fn")})
    tp, fp, fn = (n[key] for key in ("tp", "fp", "fn"))
    return {**dict(n), "precision": tp / (tp + fp) if tp + fp else None,
            "recall": tp / (tp + fn) if tp + fn else None,
            "f1": 2 * tp / (2 * tp + fp + fn) if tp + fp + fn else None}


def collect(directory, labels):
    turns, runs = [], []
    for file in sorted(directory.glob("*-round-*.json")):
        run = load(file)
        case, round_number = run["case"], run["round"]
        messages = [step for step in run["turns"] if "text" in step]
        if len(messages) != len(labels[case]):
            raise ValueError(f"Mismatched annotated turns for {case}")
        checks = []
        for step, gold in zip(messages, labels[case]):
            response = step.get("response") or {}
            data = response.get("data") or {}
            items = data.get("items", [])
            today = date.fromisoformat(run["today"])
            strict = score(gold["events"], items, today)
            kind = score(gold["events"], items, today, kind_only=True)
            route = data.get("interpretation")
            sources = [item["id"] for item in data.get("sources", [])]
            assertions = {
                "response": response.get("code") == 200,
                "route": route == gold["route"],
                "zero_writes": step["newBills"] == 0 and step["balancesUnchanged"],
            }
            if "ready" in gold:
                assertions["ready"] = data.get("ready") == gold["ready"]
            if "source" in gold:
                assertions["source"] = gold["source"] in sources if gold["source"] else not sources
            if "candidateCount" in gold:
                assertions["candidateCount"] = sum(len(i.get("candidates", [])) for i in items) == gold["candidateCount"]
            if "pendingCount" in gold:
                assertions["pendingCount"] = len(data.get("pending", [])) == gold["pendingCount"]
            if "tool" in gold:
                assertions["tool"] = gold["tool"] in data.get("tools", [])
            passed = all(assertions.values()) and not (strict["fn"] or strict["fp"])
            turns.append({"case": case, "round": round_number, "turn": step["turn"], "text": step["text"],
                          "route": route, "expected_route": gold["route"], "checks": assertions, "passed": passed,
                          "message": data.get("message") or response.get("message"), "strict": strict, "kind": kind})
            checks.append(passed)
        confirmations = []
        for step in [row for row in run["turns"] if "action" in row]:
            response = step.get("response") or {}
            data = response.get("data") or {}
            correct = (response.get("code") == 200 and step["newBills"] == step["expectedNewBills"]
                       and (step["action"] != "retry_confirmation" or data.get("alreadySaved") is True))
            confirmations.append({"turn": step["turn"], "action": step["action"], "passed": correct,
                                  "newBills": step["newBills"], "expectedNewBills": step["expectedNewBills"],
                                  "message": response.get("message")})
            checks.append(correct)
        runs.append({"case": case, "round": round_number, "passed": all(checks),
                     "modelCalls": run["modelCalls"], "confirmations": confirmations})
    if (len(runs) != 2 * len(labels) or {(r["case"], r["round"]) for r in runs} !=
            {(case, round_number) for case in labels for round_number in (1, 2)}):
        raise ValueError("Expected exactly two real runs for every case")
    if not any(run["modelCalls"] for run in runs):
        raise ValueError("No real-model attempts were recorded")
    return turns, runs


def pct(value):
    return f"{value:.1%}" if value is not None else "—"


def render(report, titles):
    lines = [
        "# Ledger 复杂场景真实模型评测", "",
        "原始 12 组场景各运行两遍。以合成账本执行原始话术，超时和丢失确认回包只在集成测试中注入。",
        "严格匹配要求事件类型和已标注字段完全相符，事件顺序不限，采用一对一匹配。补充或更正按每个用户轮之后的完整草稿快照计分。确认及账单变化另算。",
        "", "| 口径 | TP | FP | FN | 精确率 | 召回率 | F1 |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    rows = {"全部轮次，严格": report["strict"], "预期走模型的轮次，严格": report["model_expected"],
            "全部轮次，仅事件类型": report["kind_only"],
            **{f"第 {round_number} 次运行，严格": value for round_number, value in report["rounds"].items()}}
    for label, m in rows.items():
        lines.append(f"| {label} | {m['tp']} | {m['fp']} | {m['fn']} | {pct(m['precision'])} | {pct(m['recall'])} | {pct(m['f1'])} |")
    lines += [
        "", f"整条场景符合预期 {report['scenarios_passed']}/{len(report['runs'])}，"
        f"确认符合预期 {report['confirmations_passed']}/{report['confirmations_total']}，"
        f"记录模型请求 {report['model_calls']} 次，路由分布 {report['routes']}。", "", "## 逐轮差异", "",
    ]
    for turn in report["turns"]:
        if turn["passed"]:
            continue
        lines += [f"### {titles[turn['case']]} · 第 {turn['round']} 次，第 {turn['turn']} 步", "", f"> {turn['text']}", ""]
        for key, caption in [("missing", "漏匹配的标注"), ("extra", "未匹配的输出"), ("field_differences", "字段差异")]:
            if turn["strict"][key]:
                lines.append(f"- {caption} " + json.dumps(turn["strict"][key], ensure_ascii=False))
        failed = [name for name, yes in turn["checks"].items() if not yes]
        if failed:
            lines.append(f"- 其他差异 {'、'.join(failed)}。路由 {turn['route']}。响应 {turn['message']}")
        lines.append("")
    lines += ["## 确认差异", ""]
    for run in report["runs"]:
        for row in run["confirmations"]:
            if not row["passed"]:
                lines.append(f"- {titles[run['case']]} · 第 {run['round']} 次，第 {row['turn']} 步。"
                             f"预期新增 {row['expectedNewBills']} 笔，实际 {row['newBills']} 笔。{row['message'] or ''}")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("raw_dir", type=Path)
    parser.add_argument("--output", type=Path, default=ROOT / "output" / "Ledger_复杂场景真实评测")
    args = parser.parse_args()
    labels = load(FIXTURES / "complex_events.json")
    titles = {case["id"]: case["title"] for case in load(FIXTURES / "complex_dialogue_cases.json")}
    if set(labels) != set(titles):
        raise ValueError("Event labels must cover all original scenarios")
    turns, runs = collect(args.raw_dir, labels)
    confirms = [item for run in runs for item in run["confirmations"]]
    report = {
        "strict": aggregate(turns), "kind_only": aggregate(turns, "kind"),
        "model_expected": aggregate([t for t in turns if t["expected_route"] == "MODEL"]),
        "rounds": {i: aggregate([t for t in turns if t["round"] == i]) for i in (1, 2)},
        "routes": dict(Counter(t["route"] or "ERROR" for t in turns)),
        "model_calls": sum(r["modelCalls"] for r in runs),
        "scenarios_passed": sum(r["passed"] for r in runs),
        "confirmations_total": len(confirms), "confirmations_passed": sum(c["passed"] for c in confirms),
        "turns": turns, "runs": runs,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.with_suffix(".json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    args.output.with_suffix(".md").write_text(render(report, titles), encoding="utf-8")
    print(json.dumps({key: value for key, value in report.items() if key not in {"turns", "runs"}}, ensure_ascii=False))


if __name__ == "__main__":
    main()

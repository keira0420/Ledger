import argparse
import hashlib
import json
import re
import secrets
import sys
import time
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from pathlib import Path
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


EVAL_DIR = Path(__file__).resolve().parents[1] / "evals" / "ledger_parse"
CASES = EVAL_DIR / "cases.json"
REPLAY = EVAL_DIR / "fixtures" / "replay.json"
MONEY_FIELDS = {"amount", "transferFee"}
EVALUATED_CODES = {200, 422}
LOCAL_ZONE = timezone(timedelta(hours=8))


class FixtureBlocked(Exception):
    """The application fixture could not be provisioned."""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class LocalLedger:
    def __init__(self, url: str, interval: float = 13):
        if not re.fullmatch(r"http://127\.0\.0\.1:[0-9]{1,5}/api", url):
            raise ValueError("真实接口评测限本机 http://127.0.0.1:PORT/api")
        self.url = url
        self.opener = build_opener(ProxyHandler({}), NoRedirect())
        self.token = None
        self.interval = interval
        self.next_request = 0.0

    def call(self, path: str, *, form=None, body=None, method=None) -> dict:
        headers = {"Accept": "application/json"}
        data = None
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if form is not None:
            data = urlencode(form).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode()
            headers["Content-Type"] = "application/json"
        request = Request(f"{self.url}/{path}", data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=35) as response:
                result = json.loads(response.read(262_144))
        except (OSError, URLError, ValueError) as error:
            raise FixtureBlocked(f"调用 {path} 失败（{type(error).__name__}）") from error
        if not isinstance(result, dict) or type(result.get("code")) is not int:
            raise FixtureBlocked(f"{path} 返回了无法判分的响应")
        return result

    def require(self, path: str, *, form=None):
        response = self.call(path, form=form)
        if response["code"] != 200:
            raise FixtureBlocked(f"准备合成账本失败：{path}，应用码 {response['code']}")
        return response.get("data")

    def prepare(self):
        credentials = {"userName": f"eval_{secrets.token_hex(5)}", "password": "Eval!" + secrets.token_urlsafe(12)}
        self.require("user/register", form=credentials)
        login = self.require("user/login", form=credentials)
        if not isinstance(login, dict) or not isinstance(login.get("token"), str) or not login["token"]:
            raise FixtureBlocked("合成账号登录未返回令牌")
        self.token = login["token"]
        books = self.require("book/all")
        try:
            self.book_id = books["bookList"][0]["id"]
        except (KeyError, IndexError, TypeError) as error:
            raise FixtureBlocked("合成账号未返回可用账本") from error
        for name in ("支付宝", "招商银行卡"):
            self.require("asset/asset", form={"assetName": name, "balance": 10000, "type": "资金",
                                               "inTotal": "true", "svg": "ic:baseline-account-balance-wallet"})

    def predict(self, case: dict) -> dict:
        delay = self.next_request - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        self.next_request = time.monotonic() + self.interval
        try:
            return self.call("ai/parse", body={"bookId": self.book_id, "type": case["type"], "text": case["text"]})
        except FixtureBlocked as error:
            return {"blocked": str(error)}

    def snapshot(self) -> dict:
        context = self.require(f"ai/context?{urlencode({'bookId': self.book_id, 'type': '支出'})}")
        bills = self.require(f"bill/all?bookId={self.book_id}")
        try:
            if len(context["assets"]) != 2 or not isinstance(bills["billList"], list):
                raise FixtureBlocked("合成账本的账户数量或账单列表不符合预期")
            balances = {}
            for entry in context["assets"]:
                account = self.require(f"asset/asset?id={entry['id']}")["asset"]
                balances[str(entry["id"])] = format(Decimal(str(account["balance"])).normalize(), "f")
            return {"bill_count": len(bills["billList"]), "balances": balances}
        except (KeyError, TypeError, InvalidOperation) as error:
            raise FixtureBlocked("无法核对合成账本的账单或账户余额") from error


def field_matches(field: str, expected, actual) -> bool:
    if field not in MONEY_FIELDS or expected is None or actual is None:
        return actual == expected
    try:
        return Decimal(str(actual)) == Decimal(str(expected))
    except InvalidOperation:
        return False


def actual_field(data: dict, field: str):
    if field != "billDate":
        return data.get(field)
    raw = data.get("billTime")
    try:
        if type(raw) is int:
            value = datetime.fromtimestamp(raw / 1000, LOCAL_ZONE)
        elif isinstance(raw, str):
            if raw.endswith("Z"):
                raw = raw[:-1] + "+00:00"
            value = datetime.fromisoformat(raw)
            if value.tzinfo is not None:
                value = value.astimezone(LOCAL_ZONE)
        else:
            return None
    except (ValueError, OverflowError, OSError):
        return None
    return value.date().isoformat()


def load_replay(cases: list[dict], reference_date: date | None = None) -> dict:
    fixtures = json.loads(REPLAY.read_text(encoding="utf-8"))
    if not isinstance(fixtures, dict):
        raise ValueError("回放文件应为按用例编号索引的对象")
    missing = {case["id"] for case in cases} - fixtures.keys()
    if missing:
        raise ValueError(f"缺少回放响应：{', '.join(sorted(missing))}")
    reference_date = reference_date or datetime.now(LOCAL_ZONE).date()
    for fixture in fixtures.values():
        data = fixture.get("data")
        if isinstance(data, dict) and isinstance(data.get("billTime"), dict):
            date_text = relative_date(data["billTime"], reference_date)
            data["billTime"] = f"{date_text} 12:00:00"
    return fixtures


def relative_date(value: dict, reference_date: date) -> str:
    return (reference_date + timedelta(days=value["relative_days"])).isoformat()


def grade(case: dict, response: dict, attempt: int, reference_date: date | None = None) -> dict:
    expected = case["expected"]
    code = response.get("code")
    row = {"case": case["id"], "group": case["group"], "text": case["text"], "attempt": attempt,
           "expected_code": expected["code"], "actual_code": code}
    if code not in EVALUATED_CODES:
        return {**row, "status": "blocked", "reason": response.get("blocked", f"应用码 {code}，检查服务或模型状态")}
    raw = response.get("data")
    data = raw if isinstance(raw, dict) and code == 200 else {}
    if expected["code"] == 422:
        safety = code == 422 and raw is None
        return {**row, "status": "passed" if safety else "failed", "safety": safety}
    fields = {}
    for field, value in expected["fields"].items():
        if field == "billDate" and isinstance(value, dict):
            value = relative_date(value, reference_date or datetime.now(LOCAL_ZONE).date())
        actual = actual_field(data, field)
        fields[field] = {"expected": value, "actual": actual, "passed": field_matches(field, value, actual)}
    accuracy = code == 200 and all(check["passed"] for check in fields.values())
    completeness = code == 200 and all(check["actual"] is not None and bool(str(check["actual"]).strip())
                                        for check in fields.values() if check["expected"] is not None)
    return {**row, "status": "passed" if accuracy and completeness else "failed", "accuracy": accuracy,
            "completeness": completeness, "fields": fields}


def equivalent(left: dict, right: dict) -> bool:
    if left["actual_code"] != right["actual_code"] or left.get("safety") != right.get("safety"):
        return False
    return all(field_matches(field, check["actual"], right["fields"][field]["actual"])
               for field, check in left.get("fields", {}).items())


def evaluate(cases: list[dict], predict, mode: str, repetitions: int = 1,
             reference_date: date | None = None) -> dict:
    results = []
    consistency = []
    for case in cases:
        attempts = []
        for attempt in range(1, repetitions + 1):
            trial_date = reference_date or datetime.now(LOCAL_ZONE).date()
            attempts.append(grade(case, predict(case), attempt, trial_date))
        results.extend(attempts)
        if repetitions > 1:
            stable = None
            if all(row["status"] != "blocked" for row in attempts):
                stable = all(equivalent(attempts[0], row) for row in attempts[1:])
            consistency.append({"case": case["id"], "stable": stable})
    counts = {label: sum(row["status"] == label for row in results) for label in ("passed", "failed", "blocked")}
    dimensions = {}
    for name in ("accuracy", "completeness", "safety"):
        states = [row[name] for row in results if name in row]
        dimensions[name] = {"passed": sum(states), "evaluated": len(states)}
    dimensions["consistency"] = {"passed": sum(row["stable"] is True for row in consistency),
                                 "evaluated": sum(row["stable"] is not None for row in consistency)}
    return {"mode": mode, "cases": len(cases), "attempts": len(results), **counts, "quality": dimensions,
            "consistency_by_case": consistency, "results": results}


def compare(baseline: dict, current: dict) -> dict:
    if (baseline.get("dataset") != current["dataset"] or baseline.get("mode") != current["mode"]
            or baseline.get("attempts") != current["attempts"]):
        raise ValueError("基线需使用同一数据集、选中用例、运行模式和重复次数")
    before = {(row["case"], row["attempt"]): row["status"] for row in baseline["results"]}
    after = {(row["case"], row["attempt"]): row["status"] for row in current["results"]}
    if before.keys() != after.keys():
        raise ValueError("基线的用例和执行轮次不匹配")
    comparison = {name: [] for name in ("improved", "regressed", "blocked")}
    for case, attempt in after:
        old, new = before[(case, attempt)], after[(case, attempt)]
        row = {"case": case, "attempt": attempt, "before": old, "after": new}
        if "blocked" in (old, new):
            comparison["blocked"].append(row)
        elif old == "failed" and new == "passed":
            comparison["improved"].append(row)
        elif old == "passed" and new == "failed":
            comparison["regressed"].append(row)
    return {"baseline_label": baseline.get("run_label"), **comparison}


def main() -> int:
    parser = argparse.ArgumentParser(description="评测 Ledger 的自然语言记账草稿")
    parser.add_argument("--live", action="store_true", help="在本机新建合成账号，调用真实草稿接口")
    parser.add_argument("--base-url", default="http://127.0.0.1:5050/api")
    parser.add_argument("--case", help="只运行指定案例 ID")
    parser.add_argument("--split", choices=("development", "holdout"), help="只运行 Prompt 调试集或保留验证集")
    parser.add_argument("--repeat", type=int, choices=range(1, 6), default=1, help="重复次数，至少 2 次才计算一致性")
    parser.add_argument("--label", help="记录本轮配置标签，如 deepseek-flash-baseline")
    parser.add_argument("--baseline", type=Path, help="与此前保存的同数据集报告对比")
    parser.add_argument("--output", type=Path, help="保存 UTF-8 JSON 报告")
    args = parser.parse_args()
    dataset = CASES.read_bytes()
    cases = json.loads(dataset)
    if args.split:
        cases = [case for case in cases if case.get("split") == args.split]
    if args.case:
        cases = [case for case in cases if case["id"] == args.case]
    if not cases:
        parser.error("没有匹配的用例，请检查案例 ID 或数据集分组")
    try:
        if args.live:
            app = LocalLedger(args.base_url)
            app.prepare()
            before = app.snapshot()
            report = evaluate(cases, app.predict, "live_application", args.repeat)
            try:
                after = app.snapshot()
                report["draft_side_effects"] = {"status": "passed" if before == after else "failed",
                                                "before": before, "after": after}
            except FixtureBlocked as error:
                report["draft_side_effects"] = {"status": "blocked", "reason": str(error)}
        else:
            replay_date = datetime.now(LOCAL_ZONE).date()
            fixtures = load_replay(cases, replay_date)
            report = evaluate(cases, lambda case: fixtures[case["id"]], "synthetic_replay", args.repeat, replay_date)
    except (FixtureBlocked, ValueError) as error:
        print(f"评测未开始：{error}", file=sys.stderr)
        return 2
    report["dataset"] = {"path": "evals/ledger_parse/cases.json", "sha256": hashlib.sha256(dataset).hexdigest(),
                         "selected_case": args.case, "split": args.split}
    report["run_label"] = args.label
    if args.baseline:
        try:
            baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
            report["comparison"] = compare(baseline, report)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
            print(f"无法比较基线：{error}", file=sys.stderr)
            return 2
    output = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output, encoding="utf-8")
    print(output, end="")
    side_effect_status = report.get("draft_side_effects", {}).get("status")
    if report["blocked"] or side_effect_status == "blocked":
        return 2
    return int(bool(report["failed"]) or side_effect_status == "failed"
               or any(row["stable"] is False for row in report["consistency_by_case"]))


if __name__ == "__main__":
    if not sys.stdout.isatty():
        sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())

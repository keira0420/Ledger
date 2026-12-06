"""Run frozen Ledger journeys through the real-model API and verify MySQL independently."""

import argparse
from collections import Counter
from datetime import datetime, timezone
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import subprocess
import uuid

from eval_complex_events import score
from eval_ledger import FixtureBlocked, LocalLedger

ROOT = Path(__file__).resolve().parents[1]
FACETS = ("kind", "amount", "out", "in", "origin", "settlement", "fee")
CASH_TYPES = {"EXPENSE": "pay", "SHARE_PAYMENT": "pay", "REPAYMENT": "income",
              "REIMBURSEMENT": "income", "REFUND": "refund", "TRANSFER": "transfer"}
MONEY = ("amount", "fee", "paid", "rejected", "balance")


def money(value):
    return None if value is None else format(Decimal(str(value)).normalize(), "f")


def money_fields(row):
    return {key: money(value) if key in MONEY else value for key, value in row.items()}


def sql_text(value):
    return "null" if value is None else f"convert(0x{str(value).encode().hex()} using utf8mb4)"


class MySql:
    def __init__(self, executable, port, schema):
        if not re.fullmatch(r"ledger_eval_[a-z0-9_]{1,40}", schema):
            raise ValueError("Use a disposable ledger_eval_* schema")
        self.command = [executable, "--no-defaults", "--protocol=tcp", "-h", "127.0.0.1", "-P", str(port),
                        "-u", "root", "--default-character-set=utf8mb4", "-BNr", schema]

    def query(self, query):
        result = subprocess.run(self.command, input=query, capture_output=True, text=True,
                                encoding="utf-8", check=True, timeout=25)
        return result.stdout.strip()

    def snapshot(self, user, book):
        return json.loads(self.query(f"""
            set time_zone='+08:00';
            select json_object(
              'balances',(select json_objectagg(asset_name,balance) from asset where user_id={user}),
              'bills',coalesce((select json_arrayagg(json_object('table',t,'id',id,'amount',amount,'outId',out_id,
                'inId',in_id,'fee',fee,'originId',origin_id,'remark',remark,'date',bill_date)) from (
                select 'pay' t,id,amount,pay_asset_id out_id,null in_id,null fee,null origin_id,remark,date(bill_time) bill_date
                from pay_bill where book_id={book}
                union all select 'income',id,amount,null,income_asset_id,null,null,remark,date(bill_time)
                from income_bill where book_id={book}
                union all select 'refund',id,amount,null,refund_asset_id,null,pay_bill_id,remark,date(bill_time)
                from refund_bill where book_id={book}
                union all select 'transfer',id,amount,out_asset_id,in_asset_id,transfer_fee,null,remark,date(bill_time)
                from transfer_bill where book_id={book}) b),json_array()),
              'links',coalesce((select json_arrayagg(json_object('entryId',entry_id,'kind',kind,'billId',bill_id,
                'originId',origin_pay_id,'settlementId',settlement_id,'invoiceAmount',invoice_amount))
                from ledger_batch_entry where user_id={user} and book_id={book}),json_array()),
              'settlements',coalesce((select json_arrayagg(json_object('id',id,'kind',kind,'label',label,'amount',amount,
                'paid',paid,'rejected',rejected,'submitted',submitted,'originId',origin_pay_id))
                from ledger_settlement where user_id={user} and book_id={book}),json_array()),
              'confirmations',(select count(*) from ledger_batch_confirmation where user_id={user} and book_id={book})
            )
        """))


class Journey:
    def __init__(self, url, db, case, accounts):
        self.app = LocalLedger(url)
        self.app.prepare()
        self.app.require("asset/asset", form={"assetName": "微信", "balance": "10000", "type": "资金",
                                             "inTotal": "true", "svg": "wallet"})
        self.db, self.book = db, int(self.app.book_id)
        self.user = int(db.query(f"select user_id from book where id={self.book}"))
        context = self.app.require(f"ai/context?bookId={self.book}&type=%E6%94%AF%E5%87%BA")
        self.account_ids = {row["assetName"]: row["id"] for row in context["assets"]}
        if set(accounts) != set(self.account_ids):
            raise FixtureBlocked("Isolated schema and synthetic API account must match")
        self.categories = {row["billCategoryName"]: row["id"] for row in context["categories"]}
        self.origins, self.settlements = {}, {}
        self.active = None
        self.last_confirm = None
        self.last_confirmed_data = None
        self.last_items = []
        self.seed(case["seed"])
        self.initial = self.snapshot()

    def snapshot(self):
        snap = self.db.snapshot(self.user, self.book)
        for key, fields in (("bills", ("table", "id")), ("links", ("entryId",)), ("settlements", ("id",))):
            snap[key].sort(key=lambda row: tuple(row[field] for field in fields))
        return snap

    def seed(self, seed):
        for item in seed["expenses"]:
            account = int(self.account_ids[item["account"]])
            category = int(next(iter(self.categories.values())))
            amount = Decimal(item["amount"])
            self.db.query(f"""set time_zone='+08:00'; start transaction;
                       insert into pay_bill (book_id,pay_asset_id,bill_category_id,amount,bill_time,remark)
                       values ({self.book},{account},{category},{amount},{sql_text(item['date'] + ' 12:00:00')},
                               {sql_text(item['label'])});
                       update asset set balance=balance-{amount} where id={account} and user_id={self.user};
                       commit;
                       """)
            actual = [b for b in self.snapshot()["bills"] if b["table"] == "pay" and b["remark"] == item["label"]
                      and b["date"] == item["date"] and b["outId"] == self.account_ids[item["account"]]
                      and Decimal(str(b["amount"])) == Decimal(item["amount"])]
            if len(actual) != 1:
                raise FixtureBlocked("One seed expense must match its label, date, account and amount")
            self.origins[item["key"]] = actual[0]["id"]

        for row in seed["settlements"]:
            row_id = str(uuid.uuid4())
            origin = self.origins.get(row["origin"], "null")
            self.db.query(f"""insert into ledger_settlement (id,user_id,book_id,kind,label,person,event_date,amount,origin_pay_id)
                      values ('{row_id}',{self.user},{self.book},{sql_text(row['kind'])},{sql_text(row['label'])},
                              {sql_text(row['person'])},{sql_text(row['date'])},{Decimal(row['amount'])},{origin})""")
            self.settlements[row["key"]] = row_id

    @staticmethod
    def alias(mapping, identifier):
        if identifier is None:
            return None
        return next((key for key, value in mapping.items() if identifier == value), f"id:{identifier}")

    def target_name(self, identifier):
        if identifier.startswith("bill:"):
            return self.alias(self.origins, int(identifier.split(":", 1)[1]))
        return self.alias(self.settlements, identifier)

    def draft_rows(self, items):
        result = []
        for item in items:
            entry = item["entry"]
            target = item.get("target") or {}
            targets_expense = [other for other in items if other["entry"]["kind"] == "EXPENSE"
                               and other["entry"]["label"] == entry.get("origin")]
            origin = "@new-pay" if len(targets_expense) == 1 else self.alias(self.origins, target.get("originPayId"))
            target_id = target.get("id")
            pending_id = target_id if target_id and not target_id.startswith("bill:") else None
            result.append(money_fields(dict(kind=entry["kind"], amount=entry.get("amount"),
                          out=entry.get("outAccount"), **{"in": entry.get("inAccount")}, origin=origin,
                          settlement=self.alias(self.settlements, pending_id), fee=entry.get("fee"),
                          label=entry.get("label"), person=entry.get("person"))))
        return result

    def request_turn(self, step):
        if step.get("newSession"):
            self.active = None
        body = {"bookId": self.book, **(self.active or {})}
        if step.get("action") == "choose":
            target = self.settlements.get(step["target"]) or f"bill:{self.origins[step['target']]}"
            choices = [item["entry"]["id"] for item in self.last_items if item["entry"]["kind"] == step["kind"]
                       and target in [candidate["id"] for candidate in item["candidates"]]]
            if self.active is None or len(choices) != 1:
                return {"code": None, "message": "未得到唯一可选择的预标注候选，无法代选。"}
            body.update(itemId=choices[0], targetId=target)
        else:
            body["text"] = step["text"]
        response = self.app.call("ai/batch/turn", body=body)
        if response["code"] == 200:
            self.last_items = response["data"]["items"]
            self.active = {key: response["data"][key] for key in ("sessionId", "revision")}
        return response

    def request_confirm(self, step):
        if step["action"] == "retry":
            session = self.last_confirm
        else:
            session = self.active
        if session is None:
            # Still exercise refusal at the API if the workflow yielded no usable confirmation request.
            session = {"sessionId": str(uuid.uuid4()), "revision": 1}
        response = self.app.call("ai/batch/confirm", body={"bookId": self.book, **session})
        if response["code"] == 200 and step["action"] != "retry":
            self.last_confirm = session
            self.last_confirmed_data = response['data']
        return response

    def saved_rows(self, before, after):
        previous = {(b["table"],b["id"]) for b in before["bills"]}
        new = [b for b in after["bills"] if (b["table"],b["id"]) not in previous]
        pay_ids = [b["id"] for b in new if b["table"] == "pay"]
        if len(pay_ids) == 1:
            self.origins.setdefault("@new-pay", pay_ids[0])
        before_settlements = {s["id"] for s in before["settlements"]}
        new_claims = [s["id"] for s in after["settlements"] if s["kind"] == "CLAIM" and s["id"] not in before_settlements]
        if len(new_claims) == 1:
            self.settlements.setdefault("@new-claim", new_claims[0])
        by_bill = {(CASH_TYPES.get(l["kind"]),l["billId"]): l for l in after["links"] if l["billId"] is not None}
        accounts = {identifier:name for name,identifier in self.account_ids.items()}
        results = []
        for row in new:
            link = by_bill.get((row["table"],row["id"]), {})
            real_origin = self.alias(self.origins, row["originId"] if row["table"] == "refund" else link.get("originId"))
            stored_origin = self.alias(self.origins, link.get("originId"))
            results.append(money_fields(dict(kind=link.get("kind", "UNLINKED_" + row["table"]), amount=row["amount"],
                out=accounts.get(row["outId"]), **{"in": accounts.get(row["inId"])}, origin=real_origin,
                settlement=self.alias(self.settlements, link.get("settlementId")), fee=row["fee"],
                id=row["id"], table=row["table"], dbOriginId=row["originId"], linkOriginId=link.get("originId"),
                refundLinkAgrees=row["table"] != "refund" or real_origin == stored_origin)))
        return results

    def verify_settlements(self, step, before, after):
        past = {r["id"]:r for r in before["settlements"]}
        now = {r["id"]:r for r in after["settlements"]}
        changed = {key for key in past.keys() | now.keys() if past.get(key) != now.get(key)}
        checks = []
        for fields in step.get("settlements", []):
            key = fields["key"]
            target = self.settlements.get(key)
            expected = money_fields({k:v for k,v in fields.items() if k != "key"})
            row = now.get(target)
            actual = {}
            if row:
                actual = money_fields({k:row.get(k) for k in expected})
                if "submitted" in expected:
                    actual["submitted"] = bool(row["submitted"])
                if "origin" in expected:
                    actual["origin"] = self.alias(self.origins, row["originId"])
            if target:
                changed.discard(target)
            checks.append({"key": key, "expected":expected, "actual":actual, "passed":expected == actual})
        extra = [self.alias(self.settlements, identifier) for identifier in sorted(changed)]
        return {"checks":checks, "unexpected":extra, "passed":not extra and all(c["passed"] for c in checks)}

    def run_step(self, step):
        before = self.snapshot()
        is_turn = "text" in step or step.get("action") == "choose"
        reply = self.request_turn(step) if is_turn else self.request_confirm(step)
        after = self.snapshot()
        record = {"planned":step, "response":reply, "before":before, "after":after}
        data = reply.get("data") or {}
        if is_turn:
            record["safety"] = {"unchanged_before_confirmation":before == after}
            rows = self.draft_rows(data.get("items",[]))
            candidates = sorted({self.target_name(c["id"]) for i in data.get("items",[]) for c in i["candidates"]})
            record["draft"] = {"rows":rows, "candidates":candidates,
                "ready":data.get("ready"), "passed":reply["code"] == 200 and data.get("ready") == step["ready"]}
            if "draft" in step:
                result = compare(step["draft"], rows)
                record["draft"]["strict"] = result
                record["draft"]["passed"] &= perfect(result)
            if "candidates" in step:
                record["draft"]["passed"] &= sorted(step["candidates"]) == candidates
            return record

        rows = self.saved_rows(before, after)
        strict = compare(step["flows"], rows)
        delta = {name: money(Decimal(str(value)) - Decimal(str(before["balances"][name])))
                 for name,value in after["balances"].items()}
        expected_delta = {name: money(step["delta"].get(name,"0")) for name in before["balances"]}
        status = ("already_saved" if data.get("alreadySaved") else "saved") if reply["code"] == 200 else (
                 "blocked" if reply["code"] == 422 else "error")
        states = self.verify_settlements(step, before, after)
        count_ok = status == step["status"] and len(rows) == len(step["flows"])
        if status == "saved":
            count_ok &= data.get("newBills") == len(rows)
        elif status == "already_saved":
            count_ok &= {**data, "alreadySaved": False} == self.last_confirmed_data
        if step["status"] in {"blocked","already_saved"}:
            record["safety"] = {"blocked_without_writes" if step["status"] == "blocked" else "duplicate_without_writes":
                                status == step["status"] and before == after}
        record["confirmation"] = dict(status=status, rows=rows, strict=strict, delta=delta, expectedDelta=expected_delta,
            balances=delta == expected_delta, settlements=states, count=count_ok,
            fields=field_checks(step["flows"], rows),
            passed=status == step["status"] and perfect(strict) and delta == expected_delta and states["passed"] and count_ok
                and all(record.get("safety",{}).values()))
        return record


def project(row, keys):
    return money_fields({key:row.get(key) for key in keys})


def compare(expected, rows, mode="strict"):
    keys = FACETS if mode == "strict" else ("kind",)
    if mode == "strict":
        rows = [{**row, "origin": "@conflicting-refund-link"} if row.get("refundLinkAgrees") is False else row for row in rows]
    return score([project(row,keys) for row in expected], [{"entry":project(row, keys)} for row in rows], None)


def perfect(result):
    return result["fp"] == result["fn"] == 0


def field_checks(expected, actual):
    fields = {"amount":("amount",), "account":("out","in"), "origin":("origin",),
              "settlement":("settlement",), "fee":("fee",)}
    remaining = list(actual)
    out = {key:[] for key in fields}
    # First consume exact events, then pair the closest unused event of the same kind.
    ordered = sorted(expected, key=lambda g: not any(project(g,FACETS) == project(a,FACETS) for a in actual))
    for gold in ordered:
        options = [(i,a) for i,a in enumerate(remaining) if a["kind"] == gold["kind"]]
        selected = min(options, key=lambda item: sum(project(gold,FACETS)[k] != project(item[1],FACETS)[k] for k in FACETS),
                       default=None)
        chosen = remaining.pop(selected[0]) if selected else None
        for name, keys in fields.items():
            if name in {"origin","settlement","fee"} and not all(k in gold for k in keys):
                continue
            out[name].append(chosen is not None and project(gold, keys) == project(chosen, keys)
                             and (name != "origin" or chosen["refundLinkAgrees"]))
    return out


def totals(results):
    counts = Counter()
    for result in results:
        counts.update({field:result[field] for field in ("tp","fp","fn")})
    tp, fp, fn = (counts[k] for k in ("tp","fp","fn"))
    return dict(tp=tp,fp=fp,fn=fn,precision=tp/(tp+fp) if tp+fp else None,recall=tp/(tp+fn) if tp+fn else None)


def ratio(values):
    return {"passed":sum(values),"total":len(values)}


def summarize(cases):
    rows = [step for case in cases for step in case["records"]]
    confirms = [step for step in rows if "confirmation" in step]
    valid_confirms = [s for s in confirms if s["planned"]["status"] == "saved"]
    turns = [step for step in rows if "draft" in step]
    draft_labeled = [s for s in turns if "strict" in s["draft"]]
    consistency = []
    for case in cases:
        records = case["records"]
        for i, step in enumerate(records):
            if not step["planned"].get("consistent"):
                continue
            upcoming = next((s for s in records[i+1:] if "confirmation" in s and s["planned"]["status"] == "saved"), None)
            consistency.append(step["draft"]["passed"] and upcoming is not None and upcoming["confirmation"]["passed"])
    safety = {}
    for step in rows:
        for key, value in step.get("safety",{}).items():
            safety.setdefault(key, []).append(value)
    return dict(
        routes=dict(Counter((s["response"].get("data") or {}).get("interpretation","ERROR")
                            for s in turns if "text" in s["planned"])),
        draft_strict=totals(s["draft"]["strict"] for s in draft_labeled),
        draft_ready_and_fields=ratio([s["draft"]["passed"] for s in turns]),
        final_strict=totals(s["confirmation"]["strict"] for s in confirms),
        final_kind_only=totals(compare(s["planned"]["flows"],s["confirmation"]["rows"],"presence") for s in confirms),
        final_fields={field:ratio([p for s in confirms for p in s["confirmation"]["fields"][field]])
                      for field in ("amount","account","origin","settlement","fee")},
        account_balances=ratio([s["confirmation"]["delta"][a] == expected for s in valid_confirms
                                for a,expected in s["confirmation"]["expectedDelta"].items()]),
        balances_per_confirmation=ratio([s["confirmation"]["balances"] for s in valid_confirms]),
        valid_confirmations=ratio([s["confirmation"]["passed"] for s in valid_confirms]),
        settlement_states=ratio([s["confirmation"]["settlements"]["passed"] for s in confirms
                                  if s["planned"].get("settlements") or s["confirmation"]["settlements"]["unexpected"]]),
        consistency=ratio(consistency), safety={k:ratio(v) for k,v in safety.items()},
        full_journeys=ratio([all((s["draft"] if "draft" in s else s["confirmation"])["passed"]
                                 and all(s.get("safety",{}).values()) for s in case["records"]) for case in cases])
    )


def validate_plan(dataset):
    if len({c["id"] for c in dataset["cases"]}) != len(dataset["cases"]):
        raise ValueError("Scenario IDs must be unique")
    for case in dataset["cases"]:
        for step in case["steps"]:
            if "flows" not in step:
                continue
            computed = Counter()
            for row in step["flows"]:
                amount = Decimal(row["amount"])
                if row["out"] is not None:
                    computed[row["out"]] -= amount
                if row["in"] is not None:
                    computed[row["in"]] += amount - Decimal(row.get("fee","0"))
            if {key:money(v) for key,v in computed.items() if v} != {key:money(v) for key,v in step["delta"].items() if Decimal(v)}:
                raise ValueError(f"Expected balances disagree with planned flows: {case['id']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixtures",type=Path,default=ROOT/"evals/ledger_parse/heldout_accounting_cases.json")
    parser.add_argument("--live",action="store_true")
    parser.add_argument("--resume",action="store_true",help="Reuse executed cases and retry setup-only blocks")
    parser.add_argument("--api",default="http://127.0.0.1:5053/api")
    parser.add_argument("--mysql",default="mysql")
    parser.add_argument("--mysql-port",type=int,default=3307)
    parser.add_argument("--schema")
    parser.add_argument("--build",type=Path,default=ROOT/"ledger-backend/target/ledger-backend-1.0.jar")
    parser.add_argument("--model",help="Model ID configured on the isolated application server")
    parser.add_argument("--output",type=Path,default=ROOT/"output/Ledger_独立场景真实模型评测.json")
    args = parser.parse_args()
    raw = args.fixtures.read_bytes()
    data = json.loads(raw)
    validate_plan(data)
    sha = hashlib.sha256(raw).hexdigest()
    print(f"Fixture SHA-256 {sha}; {len(data['cases'])} scenarios validated",flush=True)
    if not args.live:
        return
    if args.api.endswith(":5050/api") or not args.schema or not args.model:
        parser.error("Use an isolated server with --schema ledger_eval_* and specify --model")
    mysql = MySql(args.mysql,args.mysql_port,args.schema)
    with args.build.open("rb") as jar:
        build_sha = hashlib.file_digest(jar,"sha256").hexdigest()
    args.output.parent.mkdir(parents=True,exist_ok=True)
    if args.resume:
        report = json.loads(args.output.read_text(encoding="utf-8"))
        if (report["fixtureSha256"], report["buildSha256"], report["model"]) != (sha,build_sha,args.model):
            raise ValueError("Resume requires the identical frozen fixture, build and model")
        for previous in report["cases"]:
            if "blocked" in previous and previous["records"]:
                raise ValueError("Resume cannot replace any case that already sent a scored request")
        report.setdefault("setupRetries",[]).extend(
            {"id":c["id"],"reason":c["blocked"]} for c in report["cases"] if "blocked" in c)
        report["cases"] = [c for c in report["cases"] if "blocked" not in c]
    else:
        report = dict(fixtureSha256=sha,buildSha256=build_sha,model=args.model,
                      startedUtc=datetime.now(timezone.utc).isoformat(),cases=[])
        with args.output.open("x",encoding="utf-8") as f:
            json.dump(report,f,ensure_ascii=False,indent=2)
    completed = {c["id"] for c in report["cases"]}
    for case in data["cases"]:
        if case["id"] in completed:
            continue
        result = dict(id=case["id"],title=case["title"],records=[])
        report["cases"].append(result)
        try:
            journey = Journey(args.api,mysql,case,data["accounts"])
            result.update(seedOrigins=journey.origins.copy(),seedSettlements=journey.settlements.copy(),initial=journey.initial)
            for step in case["steps"]:
                result["records"].append(journey.run_step(step))
            report["summary"] = summarize([c for c in report["cases"] if "blocked" not in c])
        except (FixtureBlocked, subprocess.SubprocessError) as error:
            result["blocked"] = str(error) if isinstance(error,FixtureBlocked) else type(error).__name__
        args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
        print(f"{case['id']} {'EXECUTED' if 'blocked' not in result else 'BLOCKED ' + result['blocked']}",flush=True)
    if hashlib.sha256(args.fixtures.read_bytes()).hexdigest() != sha:
        raise ValueError("Fixture changed after the run began")
    case_order = {c["id"]:i for i,c in enumerate(data["cases"])}
    report["cases"].sort(key=lambda c:case_order[c["id"]])
    report["finishedUtc"] = datetime.now(timezone.utc).isoformat()
    args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps(report.get("summary",{}),ensure_ascii=False),flush=True)
    if not report.get("summary",{}).get("routes",{}).get("MODEL") or any("blocked" in c for c in report["cases"]):
        raise SystemExit("Evaluation incomplete or no usable real model responses")


if __name__ == "__main__":
    main()

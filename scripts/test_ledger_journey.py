"""Exercise Ledger from a new account through real local HTTP requests."""

import argparse
import json
import secrets
import sys
from datetime import datetime
from decimal import Decimal
from pathlib import Path
from urllib.parse import urlencode

from eval_ledger import LOCAL_ZONE, FixtureBlocked, LocalLedger


class Journey:
    def __init__(self, base_url):
        self.base_url = base_url
        self.checks = []

    def check(self, step, condition, detail=None):
        passed = bool(condition)
        row = {"step": step, "passed": passed}
        if not passed and detail:
            row["detail"] = detail
        self.checks.append(row)
        print(("PASS " if passed else "FAIL ") + step, flush=True)
        if not passed:
            raise AssertionError(step + (f" ({detail})" if detail else ""))

    def request(self, app, step, route, *, query=None, code=200, message=None, **options):
        path = route if query is None else f"{route}?{urlencode(query)}"
        response = app.call(path, **options)
        actual = response["code"]
        text = response.get("message", "")
        self.check(step, actual == code and (message is None or message in text), f"业务码 {actual}，{text}")
        return response.get("data")

    def fresh_account(self, label):
        client = LocalLedger(self.base_url)
        credentials = {"userName": "journey_" + secrets.token_hex(6), "password": "Test!" + secrets.token_urlsafe(12)}
        self.request(client, f"{label}注册", "user/register", form=credentials)
        response = self.request(client, f"{label}登录", "user/login", form=credentials)
        self.check(f"{label}拿到登录凭证", bool(response.get("token")))
        client.token = response["token"]
        return client


def money(value):
    return Decimal(str(value))


def run(run_test, populated_report):
    app = run_test.fresh_account("主账号")
    request = run_test.request
    check = run_test.check
    timestamp = datetime.now(LOCAL_ZONE).strftime("%Y-%m-%d %H:%M:%S")
    month = timestamp[:7]
    icon = "ic:baseline-account-balance-wallet"

    def books(label):
        return request(app, label, "book/all")["bookList"]

    def assets(label):
        return request(app, label, "asset/all")["assetList"]

    def categories(label, current_book, kind):
        return request(app, label, "book/bill-category", query={"bookId": current_book, "type": kind})["billCategoryList"]

    def bills(label, current_book):
        return request(app, label, "bill/all", query={"bookId": current_book})["billList"]

    def named(items, field, name):
        return next((item for item in items if item[field] == name), None)

    def balance(label, asset_id, expected):
        current = request(app, label, "asset/asset", query={"id": asset_id})["asset"]
        check(label + "余额正确", money(current["balance"]) == money(expected))
        return current

    default_books = books("打开默认账本")
    check("新用户只有一个默认账本", len(default_books) == 1)
    book = default_books[0]["id"]
    context = request(app, "打开助手的初始上下文", "ai/context", query={"bookId": book, "type": "支出"})
    meals = named(context["categories"], "billCategoryName", "三餐")
    check("默认分类已创建，资产与账单为空", meals is not None and not context["assets"]
          and not bills("查看新账本账单", book))
    check("初始预算列表为空", not request(app, "查看新账本预算", "budget/budget/all", query={"bookId": book})["budgetList"])
    guidance = request(app, "空账户仍可查退款规则", "ai/conversation/turn",
                       body={"bookId": book, "type": "支出", "text": "退款怎么记？"})
    check("返回规则来源且草稿为空", guidance["step"] == "GUIDANCE" and not guidance["draft"]
          and guidance["sources"][0]["id"] == "refund-origin")
    request(app, "取消规则会话", "ai/conversation/cancel",
            body={"bookId": book, "type": "支出", "sessionId": guidance["sessionId"]})
    request(app, "缺账户时返回明确的添加提示", "ai/conversation/turn", code=422, message="至少一个账户",
            body={"bookId": book, "type": "支出", "text": "午饭用支付宝付的"})
    empty = request(app, "打开空账本月报", "ai/monthly-report", body={"bookId": book, "month": month})
    check("空账本月报显示暂无账单", empty["source"] == "EMPTY" and empty["facts"]["current"]["entries"] == 0)

    credit = {"assetName": "招商银行卡", "type": "信用卡", "balance": "0", "billDate": 1,
              "repayDate": 31, "quota": "99999999.99", "inTotal": "true", "svg": "circle-flags:ec-w"}
    request(app, "截图中的超大信用卡额度被明确拒绝", "asset/asset", code=422, message="总额度",
            form={**credit, "quota": "1000000000"})
    request(app, "信用卡额度刚超上限被拒绝", "asset/asset", code=422, message="99,999,999.99",
            form={**credit, "quota": "100000000.00"})
    request(app, "信用卡额度三位小数被拒绝", "asset/asset", code=422, message="两位小数",
            form={**credit, "quota": "10.001"})
    check("无效资产请求没有残留账户", not assets("查看拒绝后的资产"))
    request(app, "新增零欠款及额度上限信用卡", "asset/asset", form=credit)
    funds = {"type": "资金", "inTotal": "true", "svg": icon}
    request(app, "新增支付宝", "asset/asset", form={**funds, "assetName": "支付宝", "balance": "200"})
    request(app, "新增零余额银行卡", "asset/asset", form={**funds, "assetName": "储蓄卡", "balance": "0"})
    accounts = {item["assetName"]: item["id"] for item in assets("查询三类账户记录")}
    pay, bank, card = (accounts[name] for name in ("支付宝", "储蓄卡", "招商银行卡"))
    details = balance("查询零欠款信用卡", card, 0)
    check("信用卡额度及日期原样保存", money(details["quota"]) == money(credit["quota"])
          and details["billDate"] == 1 and details["repayDate"] == 31)
    request(app, "修改信用卡名称和额度", "asset/asset", method="PATCH",
            form={"assetId": card, "assetName": "招商信用卡", "quota": "5000"})
    request(app, "修改额度也拒绝超限", "asset/asset", method="PATCH", code=422, message="总额度",
            form={"assetId": card, "quota": "100000000.00"})
    details = balance("查询修改后的信用卡", card, 0)
    check("无效更新保留已保存的名称和额度", details["assetName"] == "招商信用卡" and money(details["quota"]) == 5000)

    request(app, "新增第二个账本", "book/book", form={"title": "测试账本", "beginDate": 1})
    second = named(books("查询新建账本"), "title", "测试账本")["id"]
    request(app, "修改账本名称", "book/book", method="PATCH", form={"id": second, "title": "改名后的测试账本"})
    renamed = request(app, "查询改名后的账本详情", "book/book", query={"id": second})["book"]
    check("改名保留账本编号", renamed["title"] == "改名后的测试账本" and renamed["id"] == second)
    request(app, "账本不允许改成已有名称", "book/book", method="PATCH", code=400, message="标题",
            form={"id": second, "title": default_books[0]["title"]})

    request(app, "新增自定义支出分类", "book/bill-category",
            form={"bookId": book, "billCategoryName": "出行测试", "type": "支出", "svg": icon})
    created = named(categories("查询新增分类", book, "支出"), "billCategoryName", "出行测试")["id"]
    request(app, "修改分类名称", "book/bill-category", method="PUT",
            query={"id": created, "billCategoryName": "城市出行测试", "bookId": book, "type": "支出"})
    check("分类名称已更新", named(categories("复查支出分类", book, "支出"), "id", created)["billCategoryName"] == "城市出行测试")
    wages = named(categories("查询收入分类", book, "收入"), "billCategoryName", "工资")["id"]
    request(app, "设置总预算", "budget/budget/total", method="PATCH", form={"bookId": book, "totalBudget": "100"})
    request(app, "新增三餐预算", "budget/budget", form={"bookId": book, "billCategoryId": meals["id"], "limit": "50"})
    budget = request(app, "查询分类预算", "budget/budget/all", query={"bookId": book})["budgetList"][0]
    request(app, "修改三餐预算", "budget/budget", method="PATCH", form={"budgetId": budget["id"], "limit": "45"})
    updated = request(app, "验证预算修改", "budget/budget/all", query={"bookId": book})["budgetList"][0]
    check("修改后的额度正确", money(updated["limit"]) == 45)

    first = request(app, "发送午饭用支付宝付的", "ai/conversation/turn",
                    body={"bookId": book, "type": "支出", "text": "午饭用支付宝付的"})
    check("追问金额并记住支付宝", first["step"] == "AMOUNT" and first["outAccount"] == "支付宝"
          and first["draft"] is None and first["revision"] == 1)
    second_turn = request(app, "回复 38.50 元", "ai/conversation/turn", body={
        "bookId": book, "type": "支出", "sessionId": first["sessionId"], "revision": first["revision"], "text": "38.50 元"
    })
    draft = second_turn["draft"]
    check("补金额后生成正确草稿", second_turn["step"] == "READY" and second_turn["sessionId"] == first["sessionId"]
          and second_turn["revision"] == 2 and draft["outAssetId"] == pay
          and draft["billCategoryId"] == meals["id"] and money(draft["amount"]) == money("38.50"))
    check("生成草稿时账单仍为空", not bills("确认前查账单", book))
    balance("确认前查支付宝", pay, 200)
    request(app, "确认保存", "ai/confirm", body=draft)
    repeated = request(app, "重复提交确认", "ai/confirm", body=draft)
    items = bills("确认后查账单", book)
    check("重复确认只记一笔", repeated["alreadySaved"] and len(items) == 1)
    expense = items[0]["id"]
    balance("确认后查余额", pay, "161.50")
    alerts = request(app, "查看预算联动", "ai/budget-alerts", query={"bookId": book})
    check("三餐预算超过八成触发提醒", any(item["level"] == "WARNING" for item in alerts["items"]))
    request(app, "拒绝删除仍被引用的账户", "asset/asset", method="DELETE", query={"id": pay},
            code=422, message="账单引用")
    request(app, "修改支出金额与备注", "bill/bill", method="PATCH",
            form={"id": expense, "type": "支出", "amount": "40.25", "remark": "修改后的午饭"})
    entry = request(app, "查询修改后的单笔支出", "bill/bill", query={"id": expense, "type": "支出"})
    check("支出金额及备注已修改", money(entry["amount"]) == money("40.25") and entry["remark"] == "修改后的午饭")
    balance("修改支出后的余额", pay, "159.75")

    def add_bill(label, current_book, kind, amount, **fields):
        request(app, label, "bill/bill", form={"bookId": current_book, "type": kind, "amount": amount,
                                               "time": timestamp, **fields})

    add_bill("新增收入", book, "收入", "100", inAssetId=pay, billCategoryId=wages)
    add_bill("新增含手续费转账", book, "转账", "20", outAssetId=pay, inAssetId=bank, transferFee="2")
    add_bill("在原支出登记退款", book, "退款", "10", payBillId=expense, inAssetId=pay)
    listed = {item["type"]: item["id"] for item in bills("查询四种账单", book)}
    check("查到支出、收入、转账、退款四种账单", set(listed) == {"支出", "收入", "转账", "退款"})
    balance("四笔账单后的支付宝余额", pay, "249.75")
    balance("转账扣除手续费后的到账余额", bank, "18")
    for kind, expected, changes in (
        ("收入", "105", {}),
        ("转账", "25", {"transferFee": "3"}),
        ("退款", "12", {}),
    ):
        request(app, f"修改{kind}金额", "bill/bill", method="PATCH",
                form={"id": listed[kind], "type": kind, "amount": expected, **changes})
        entry = request(app, f"查询修改后的{kind}账单", "bill/bill", query={"id": listed[kind], "type": kind})
        check(f"{kind}修改后的值正确", money(entry["amount"]) == money(expected)
              and (kind != "转账" or money(entry["transferFee"]) == 3))
    request(app, "拒绝把转账改成同账户转账", "bill/bill", method="PATCH", code=422, message="账户不能相同",
            form={"id": listed["转账"], "type": "转账", "inAssetId": pay})
    request(app, "拒绝退款超过原支出", "bill/bill", method="PATCH", code=422, message="可退金额",
            form={"id": listed["退款"], "type": "退款", "amount": "50"})
    balance("修改收入、转账及退款后的支付宝余额", pay, "251.75")
    balance("修改转账后的到账余额", bank, "22")
    if populated_report:
        report = request(app, "无外部模型的月报", "ai/monthly-report", body={"bookId": book, "month": month})
        totals = report["facts"]["current"]
        check("基础月报收入、净支出及结余正确", report["source"] == "RULES"
              and money(totals["income"]) == 105 and money(totals["netExpense"]) == money("31.25")
              and money(totals["balance"]) == money("73.75"))
    for kind in ("退款", "转账", "收入", "支出"):
        request(app, f"删除{kind}账单", "bill/bill", method="DELETE", query={"id": listed[kind], "type": kind})
    check("删除后账单列表为空", not bills("复查已清空的测试账单列表", book))
    balance("删除全部测试账单还原支付宝余额", pay, 200)
    balance("删除转账还原储蓄卡余额", bank, 0)
    request(app, "删除分类预算", "budget/budget", method="DELETE", query={"budgetId": budget["id"]})
    check("删除后预算列表为空", not request(app, "复查预算", "budget/budget/all", query={"bookId": book})["budgetList"])
    request(app, "删除自定义分类", "book/bill-category", method="DELETE", query={"id": created})
    check("删除后分类列表中找不到该项", named(categories("复查剩余分类", book, "支出"), "id", created) is None)

    other = run_test.fresh_account("隔离账号")
    request(other, "其他用户无法查询该信用卡", "asset/asset", query={"id": card}, code=403)
    request(other, "其他用户无法删除该信用卡", "asset/asset", method="DELETE", query={"id": card}, code=403)
    request(other, "其他用户无法修改该账本", "book/book", method="PATCH",
            form={"id": second, "title": "不应成功"}, code=403)
    request(other, "其他用户无法接续原会话", "ai/conversation/turn", code=403, body={
        "bookId": book, "type": "支出", "sessionId": first["sessionId"], "revision": 2, "text": "50 元"
    })
    request(LocalLedger(run_test.base_url), "匿名用户无法查看账本", "book/all", code=401)

    secondary_category = named(categories("读取第二账本默认分类", second, "支出"), "billCategoryName", "三餐")["id"]
    add_bill("第二账本新增支出", second, "支出", "10", outAssetId=pay, billCategoryId=secondary_category)
    secondary_expense = bills("查询第二账本支出", second)[0]["id"]
    add_bill("第二账本登记部分退款", second, "退款", "2", payBillId=secondary_expense, inAssetId=pay)
    balance("删除第二账本前的余额", pay, 192)
    request(app, "删除第二账本及其测试账单", "book/book", method="DELETE", query={"id": second})
    balance("删除账本后回滚账务余额", pay, 200)
    check("仅剩默认账本", [item["id"] for item in books("复查剩余账本")] == [book])
    request(app, "拒绝删除最后一个账本", "book/book", method="DELETE", query={"id": book}, code=422, message="至少保留")
    for account in (card, bank, pay):
        request(app, "删除无账单引用的账户", "asset/asset", method="DELETE", query={"id": account})
    check("删除后资产列表为空", not assets("复查测试资产列表"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:13140/api")
    parser.add_argument("--output", type=Path, default=Path("output/ledger-journey.json"))
    parser.add_argument("--offline-monthly", action="store_true", help="仅在后端模型密钥已禁用时测试有账单的基础月报")
    args = parser.parse_args()
    journey = Journey(args.base_url)
    failure = None
    try:
        run(journey, args.offline_monthly)
    except (AssertionError, FixtureBlocked, TypeError, KeyError, IndexError, ValueError) as error:
        failure = str(error)
        print(f"回归中止：{failure}", file=sys.stderr)
    result = {
        "mode": "local_http_new_account",
        "populated_monthly_report": args.offline_monthly,
        "passed": sum(check["passed"] for check in journey.checks),
        "checks": journey.checks,
        "failure": failure,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"{result['passed']}/{len(journey.checks)} 项检查通过。报告 {args.output}")
    return int(failure is not None)


if __name__ == "__main__":
    raise SystemExit(main())

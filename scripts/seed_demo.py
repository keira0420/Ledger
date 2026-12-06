"""Load the synthetic demo ledger into a separate account through the local API."""

import argparse
import json
import secrets
import sys
from decimal import Decimal
from pathlib import Path
from urllib.parse import urlencode
from uuid import NAMESPACE_URL, uuid5

from eval_ledger import FixtureBlocked, LocalLedger


ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "demo" / "ledger.json"
CREDENTIALS = ROOT / ".runtime" / "demo-account.json"


def demo_credentials() -> dict:
    CREDENTIALS.parent.mkdir(exist_ok=True)
    credentials = {"userName": f"ledger_demo_{secrets.token_hex(4)}", "password": "Demo!" + secrets.token_urlsafe(10)}
    try:
        with CREDENTIALS.open("x", encoding="utf-8") as file:
            json.dump(credentials, file, indent=2)
    except FileExistsError:
        credentials = json.loads(CREDENTIALS.read_text(encoding="utf-8"))
    if not credentials["userName"].startswith(("ledger_demo_", "where_demo_")):
        raise ValueError("演示账号须由脚本生成")
    return credentials


def call(app: LocalLedger, path: str, **kwargs):
    response = app.call(path, **kwargs)
    if response["code"] != 200:
        raise FixtureBlocked(f"{path}: {response.get('message', '')}（{response['code']}）")
    return response.get("data")


def sign_in(app: LocalLedger, credentials: dict):
    login = app.call("user/login", form=credentials)
    if login["code"] == 401:
        result = app.call("user/register", form=credentials)
        if result["code"] not in {200, 400}:
            raise FixtureBlocked(f"创建演示账号失败（{result['code']}）")
        login = app.call("user/login", form=credentials)
    if login["code"] != 200:
        raise FixtureBlocked("演示账号无法登录，请核对 .runtime/demo-account.json")
    app.token = login["data"]["token"]


def seed(app: LocalLedger, dataset: dict) -> tuple[int, int]:
    books = {book["title"]: book for book in call(app, "book/all")["bookList"]}
    for item in dataset["books"]:
        if item["name"] not in books:
            response = app.call("book/book", form={"title": item["name"], "beginDate": 1})
            if response["code"] not in {200, 400}:
                raise FixtureBlocked(f"创建账本 {item['name']} 失败（{response['code']}）")
    books = {book["title"]: book for book in call(app, "book/all")["bookList"]}

    def context(book_id: int, kind: str) -> dict:
        return call(app, "ai/context?" + urlencode({"bookId": book_id, "type": kind}))

    first_book = books[dataset["books"][0]["name"]]["id"]
    assets = {asset["assetName"]: asset["id"] for asset in context(first_book, "支出")["assets"]}
    for item in dataset["accounts"]:
        if item["name"] not in assets:
            call(app, "asset/asset", form={"assetName": item["name"], "balance": item["balance"], "type": "资金",
                                          "inTotal": "true", "svg": "ic:baseline-account-balance-wallet"})
    assets = {asset["assetName"]: asset["id"] for asset in context(first_book, "支出")["assets"]}
    category_ids = {}
    imported = {}
    for item in dataset["books"]:
        book = books[item["name"]]
        for kind in ("支出", "收入"):
            category_ids[(item["name"], kind)] = {
                category["billCategoryName"]: category["id"] for category in context(book["id"], kind)["categories"]
            }
        if Decimal(str(book["totalBudget"] or 0)) <= 0:
            query = urlencode({"bookId": book["id"], "totalBudget": item["monthlyBudget"]})
            call(app, "budget/budget/total?" + query, method="PATCH")
        existing = {budget["billCategoryId"] for budget in call(app, f"budget/budget/all?bookId={book['id']}")["budgetList"]}
        for category, limit in item["categories"].items():
            category_id = category_ids[(item["name"], "支出")][category]
            if category_id not in existing:
                call(app, "budget/budget", form={"bookId": book["id"], "billCategoryId": category_id, "limit": limit})

        # Reuse bills imported before the demo request IDs changed.
        imported[item["name"]] = {
            (saved["type"], Decimal(str(saved["amount"])), saved["remark"])
            for saved in call(app, f"bill/all?bookId={book['id']}")["billList"]
            if (saved["remark"] or "").startswith("〔示例〕")
        }

    added = duplicates = 0
    for bill in dataset["bills"]:
        book = books[bill["book"]]
        remark = "〔示例〕" + bill["remark"]
        if (bill["type"], Decimal(str(bill["amount"])), remark) in imported[bill["book"]]:
            duplicates += 1
            continue
        category_id = None
        if "category" in bill:
            category_id = category_ids[(bill["book"], bill["type"])][bill["category"]]
        request_id = uuid5(NAMESPACE_URL, f"ledger/demo/{dataset['version']}/{book['id']}/{bill['id']}")
        body = {"requestId": str(request_id), "bookId": book["id"], "type": bill["type"],
                "amount": bill["amount"], "transferFee": bill.get("transferFee"), "billTime": bill["billTime"],
                "remark": remark, "billCategoryId": category_id,
                "outAssetId": assets[bill["outAsset"]] if "outAsset" in bill else None,
                "inAssetId": assets[bill["inAsset"]] if "inAsset" in bill else None}
        confirmation = call(app, "ai/confirm", body=body)
        if confirmation["alreadySaved"]:
            duplicates += 1
        else:
            added += 1
    return added, duplicates


def main() -> int:
    parser = argparse.ArgumentParser(description="一键加载 Ledger 本地演示账单")
    parser.add_argument("--base-url", default="http://127.0.0.1:5050/api")
    args = parser.parse_args()
    try:
        dataset = json.loads(DATA.read_text(encoding="utf-8"))
        app = LocalLedger(args.base_url)
        credentials = demo_credentials()
        sign_in(app, credentials)
        added, duplicates = seed(app, dataset)
    except (FixtureBlocked, OSError, KeyError, ValueError) as error:
        print(f"演示导入失败：{error}", file=sys.stderr)
        return 1
    print(f"演示账单已就绪。新增 {added} 笔，已导入 {duplicates} 笔。")
    print(f"本地演示账号：{credentials['userName']}")
    print(f"登录密码见 {CREDENTIALS}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

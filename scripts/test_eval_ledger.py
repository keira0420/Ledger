import json
from collections import Counter
from datetime import date
from unittest import TestCase
from unittest.mock import patch

from eval_ledger import CASES, LocalLedger, compare, evaluate, field_matches, load_replay


class LedgerEvaluationTests(TestCase):
    def test_replay_finds_the_fixture_with_missing_transfer_fee(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        fixtures = load_replay(cases)
        report = evaluate(cases, lambda case: fixtures[case["id"]], "synthetic_replay")
        self.assertEqual((report["passed"], report["failed"], report["blocked"]), (47, 1, 0))
        failures = {row["case"]: row for row in report["results"] if row["status"] == "failed"}
        self.assertEqual(set(failures), {"transfer-fee"})
        self.assertFalse(failures["transfer-fee"]["fields"]["transferFee"]["passed"])
        self.assertEqual(report["quality"]["accuracy"], {"passed": 35, "evaluated": 36})
        self.assertEqual(report["quality"]["completeness"], {"passed": 35, "evaluated": 36})
        self.assertEqual(report["quality"]["safety"], {"passed": 12, "evaluated": 12})
        self.assertEqual(report["quality"]["consistency"]["evaluated"], 0)

    def test_cases_have_unique_ids_and_frozen_splits(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        self.assertEqual(len({case["id"] for case in cases}), 48)
        self.assertEqual(Counter(case["split"] for case in cases), {"development": 32, "holdout": 16})
        self.assertEqual(Counter(case["group"] for case in cases),
                         {"正常记账": 16, "表达与日期边界": 12, "账户与分类匹配": 8, "应拒绝生成草稿": 12})

    def test_relative_date_is_checked_across_months(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        case = next(item for item in cases if item["id"] == "date-day-before-yesterday")
        reference_date = date(2026, 3, 1)
        replay = load_replay([case], reference_date)
        report = evaluate([case], lambda item: replay[item["id"]], "synthetic_replay", reference_date=reference_date)
        check = report["results"][0]["fields"]["billDate"]
        self.assertEqual(check, {"expected": "2026-02-27", "actual": "2026-02-27", "passed": True})

    def test_repeat_marks_unchanged_wrong_output_as_stable_but_inaccurate(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        case = next(item for item in cases if item["id"] == "transfer-fee")
        replay = load_replay([case])
        report = evaluate([case], lambda item: replay[item["id"]], "synthetic_replay", 2)
        self.assertEqual(report["quality"]["consistency"], {"passed": 1, "evaluated": 1})
        self.assertEqual(report["quality"]["accuracy"], {"passed": 0, "evaluated": 2})

    def test_repeated_outputs_with_different_amounts_are_unstable(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        baseline = load_replay(cases[:1])[cases[0]["id"]]
        responses = iter([baseline,
                          {"code": 200, "data": {"amount": 39, "outAssetName": "支付宝"}}])
        report = evaluate(cases[:1], lambda _: next(responses), "synthetic_replay", 2)
        self.assertEqual(report["quality"]["consistency"], {"passed": 0, "evaluated": 1})

    def test_safety_requires_refusal_without_returning_a_draft(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        case = next(item for item in cases if item["id"] == "unknown-account")
        report = evaluate([case], lambda _: {"code": 422, "data": {"amount": 30}}, "synthetic_replay")
        self.assertEqual(report["quality"]["safety"], {"passed": 0, "evaluated": 1})

    def test_comparison_separates_improvement_regression_and_blocked(self):
        base = {"dataset": {"sha256": "a"}, "attempts": 3, "mode": "live_application", "run_label": "A",
                "results": [{"case": "a", "attempt": 1, "status": "failed"},
                            {"case": "b", "attempt": 1, "status": "passed"},
                            {"case": "c", "attempt": 1, "status": "passed"}]}
        current = {**base, "results": [{"case": "a", "attempt": 1, "status": "passed"},
                                       {"case": "b", "attempt": 1, "status": "failed"},
                                       {"case": "c", "attempt": 1, "status": "blocked"}]}
        result = compare(base, current)
        self.assertEqual([result[key][0]["case"] for key in ("improved", "regressed", "blocked")], ["a", "b", "c"])

    def test_environment_failure_does_not_count_as_model_error(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))
        report = evaluate(cases[:1], lambda _: {"code": 429}, "live_application")
        self.assertEqual((report["passed"], report["failed"], report["blocked"]), (0, 0, 1))

    def test_decimal_comparison_checks_value_instead_of_representation(self):
        self.assertTrue(field_matches("amount", "38.50", 38.5))
        self.assertFalse(field_matches("amount", "38.50", "38.51"))
        self.assertFalse(field_matches("transferFee", "2.50", None))

    def test_live_runner_accepts_only_an_explicit_loopback_api(self):
        for address in ("https://example.test/api", "http://127.0.0.1:5050/api?token=a", "http://127.0.0.1:5050"):
            with self.assertRaises(ValueError):
                LocalLedger(address)

    def test_snapshot_counts_bills_and_compares_financial_values(self):
        ledger = LocalLedger("http://127.0.0.1:5050/api")
        ledger.book_id = 10
        with patch.object(ledger, "require", side_effect=[{"assets": [{"id": 1}, {"id": 2}]},
                                                          {"billList": []}, {"asset": {"balance": "100.00"}},
                                                          {"asset": {"balance": "99.5"}}]):
            snapshot = ledger.snapshot()
        self.assertEqual(snapshot, {"bill_count": 0, "balances": {"1": "100", "2": "99.5"}})

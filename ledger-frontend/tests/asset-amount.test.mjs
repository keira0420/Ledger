import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import ts from "typescript";

const source = readFileSync(new URL("../src/views/asset/amount.ts", import.meta.url), "utf8");
const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ESNext } });
const { assetAmountError } = await import("data:text/javascript;base64," + Buffer.from(outputText).toString("base64"));

test("zero, two decimal places and the exact amount ceiling are accepted", () => {
    for (const amount of [0, 0.01, 38.50, 99_999_999.99]) {
        assert.equal(assetAmountError(amount, "总额度"), "");
    }
    assert.equal(assetAmountError(-99_999_999.99, "当前欠款", true), "");
});

test("the screenshot's out-of-range quota names the field and the maximum", () => {
    for (const amount of [100_000_000, 1_000_000_000, 10_000_000_000]) {
        assert.match(assetAmountError(amount, "总额度"), /总额度.*99,999,999\.99/);
    }
    assert.match(assetAmountError(-100_000_000, "当前欠款", true), /当前欠款.*99,999,999\.99/);
});

test("negative quota and sub-cent amounts produce explicit errors", () => {
    assert.match(assetAmountError(-0.01, "总额度"), /总额度.*0/);
    assert.match(assetAmountError(38.501, "资产余额"), /资产余额.*两位小数/);
});

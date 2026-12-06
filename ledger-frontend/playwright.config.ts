import { defineConfig } from "@playwright/test";

const baseURL = process.env.LEDGER_E2E_URL ?? "http://127.0.0.1:13140";
const local = new URL(baseURL);
if (local.protocol !== "http:" || !["127.0.0.1", "localhost"].includes(local.hostname)
    || local.pathname !== "/" || local.search || local.hash || local.username || local.password) {
    throw new Error("Ledger page tests require a local HTTP origin.");
}

export default defineConfig({
    testDir: "./tests/e2e",
    timeout: 120_000,
    expect: { timeout: 10_000 },
    workers: 1,
    retries: 0,
    outputDir: "test-results/e2e",
    reporter: [
        ["list", { printSteps: true }],
        ["html", { open: "never" }],
        ["json", { outputFile: "test-results/ledger-playwright.json" }]
    ],
    use: {
        baseURL: local.origin,
        browserName: "chromium",
        channel: process.env.LEDGER_E2E_CHANNEL || undefined,
        headless: true,
        viewport: { width: 1440, height: 950 },
        locale: "zh-CN",
        timezoneId: "Asia/Shanghai",
        actionTimeout: 12_000,
        navigationTimeout: 20_000,
        screenshot: "only-on-failure",
        trace: "retain-on-failure"
    }
});

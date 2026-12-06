import { randomUUID } from "node:crypto";
import { expect, test, type Locator, type Page } from "@playwright/test";

const originalBook = "日常记账测试";
const renamedBook = "日常记账测试改名";
const initialCredit = "招商测试信用卡";
const renamedCredit = "招商测试信用卡改名";
const icon = "material-symbols:wallet";

async function navigate(page: Page, name: string, path: string) {
    await page.getByRole("menuitem", { name, exact: true }).click();
    await expect(page).toHaveURL(new RegExp(path + "$"));
}

function bookSwitcher(page: Page) {
    return page.locator('[aria-label="当前账本"]');
}

async function openBookAction(page: Page, name: string) {
    const action = page.getByRole("button", { name, exact: true });
    if (!(await action.isVisible())) await bookSwitcher(page).click();
    await action.click();
}

async function openAsset(page: Page, name: string) {
    await page.getByRole("region", { name: "资产明细", exact: true }).getByText(name, { exact: true }).click();
    const detail = page.getByRole("dialog").filter({ hasText: "资产信息" });
    await expect(detail.getByLabel("资产名称", { exact: true })).toHaveValue(name);
    return detail;
}

async function closeAsset(detail: Locator) {
    await detail.getByRole("button", { name: "close", exact: true }).click();
    await expect(detail).toBeHidden();
}

test("新账号通过页面管理资产、账本，并完成多轮账单的增删改查", async ({ page }) => {
    const suffix = randomUUID();
    const account = `e2e_${suffix.replaceAll("-", "")}`;
    const password = `E2e!${suffix}`;
    const browserErrors: string[] = [];
    const writes: string[] = [];
    const paidEndpoints: string[] = [];
    page.on("pageerror", error => browserErrors.push(error.message));
    page.on("request", request => {
        const path = new URL(request.url()).pathname;
        if (path.startsWith("/api/") && ["POST", "PUT", "PATCH", "DELETE"].includes(request.method())) {
            writes.push(`${request.method()} ${path}`);
        }
        if (["/api/ai/parse", "/api/ai/monthly-report", "/api/bill/ai/parse"].includes(path)) paidEndpoints.push(path);
    });
    const count = (method: string, path: string) => writes.filter(write => write === `${method} ${path}`).length;

    await test.step("从注册页创建账号，登录后打开空白默认账本", async () => {
        await page.goto("/register");
        await page.getByLabel("账号", { exact: true }).fill(account);
        await page.getByLabel("密码", { exact: true }).fill(password);
        await page.getByLabel("确认密码", { exact: true }).fill(password);
        await page.getByRole("button", { name: /创建账号/ }).click();
        await expect(page).toHaveURL(/\/login$/);
        await page.getByLabel("账号", { exact: true }).fill(account);
        await page.getByLabel("密码", { exact: true }).fill(password);
        await page.getByRole("button", { name: /登录我的账本/ }).click();
        await expect(page).toHaveURL(/\/assistant$/);
        await expect(bookSwitcher(page)).toContainText("默认账本");
        await expect(page.getByRole("link", { name: "去资产页新增账户" })).toBeVisible();
        expect(count("POST", "/api/user/register")).toBe(1);
        expect(count("POST", "/api/user/login")).toBe(1);
    });

    await test.step("信用卡额度超限提示、零欠款保存、查看与修改", async () => {
        await page.getByRole("link", { name: "去资产页新增账户" }).click();
        await expect(page).toHaveURL(/\/asset$/);
        await page.getByRole("button", { name: "新增资产" }).click();
        const form = page.getByRole("dialog").filter({ hasText: "新增资产" });
        await form.getByText("信用卡", { exact: true }).click();
        await form.getByLabel("资产图标", { exact: true }).fill(icon);
        await form.getByLabel("资产名称", { exact: true }).fill(initialCredit);
        await form.getByLabel("当前欠款", { exact: true }).fill("0");
        await form.getByLabel("出账日", { exact: true }).fill("1");
        await form.getByLabel("还款日", { exact: true }).fill("31");
        await form.getByLabel("总额度", { exact: true }).fill("1000000000");
        await form.getByRole("button", { name: "确定", exact: true }).click();
        await expect(form.getByText(/总额度须在 0 到 99,999,999\.99 元之间/)).toBeVisible();
        await expect(form.getByLabel("资产名称", { exact: true })).toHaveValue(initialCredit);
        await expect(form.getByLabel("当前欠款", { exact: true })).toHaveValue("0");
        await expect(form.getByLabel("总额度", { exact: true })).toHaveValue("1000000000");
        expect(count("POST", "/api/asset/asset")).toBe(0);
        await form.getByLabel("总额度", { exact: true }).fill("10000");
        await form.getByRole("button", { name: "确定", exact: true }).click();
        await expect(form).toBeHidden();
        const detail = await openAsset(page, initialCredit);
        await expect(detail.getByLabel("总额度", { exact: true })).toHaveValue("10000");
        await expect(detail.getByLabel("当前欠款", { exact: true })).toHaveValue("0");
        await detail.getByRole("button", { name: "修改", exact: true }).click();
        await detail.getByLabel("资产名称", { exact: true }).fill(renamedCredit);
        await detail.getByLabel("总额度", { exact: true }).fill("100000000.00");
        await detail.getByRole("button", { name: "确定", exact: true }).click();
        await expect(detail.getByText(/总额度须在 0 到 99,999,999\.99 元之间/)).toBeVisible();
        expect(count("PATCH", "/api/asset/asset")).toBe(0);
        await detail.getByLabel("总额度", { exact: true }).fill("5000");
        await detail.getByRole("button", { name: "确定", exact: true }).click();
        await expect(detail).toBeHidden();
        const saved = await openAsset(page, renamedCredit);
        await expect(saved.getByLabel("总额度", { exact: true })).toHaveValue("5000");
        await closeAsset(saved);
    });

    await test.step("新增支付宝资金账户并读余额", async () => {
        await page.getByRole("button", { name: "新增资产" }).click();
        const form = page.getByRole("dialog").filter({ hasText: "新增资产" });
        await form.getByText("资金", { exact: true }).click();
        await form.getByLabel("资产图标", { exact: true }).fill(icon);
        await form.getByLabel("资产名称", { exact: true }).fill("支付宝");
        await form.getByLabel("资产余额", { exact: true }).fill("200");
        await form.getByRole("button", { name: "确定", exact: true }).click();
        await expect(form).toBeHidden();
        const detail = await openAsset(page, "支付宝");
        await expect(detail.getByLabel("资产余额", { exact: true })).toHaveValue("200");
        await closeAsset(detail);
    });

    await test.step("新增、改名并切换账本，刷新后仍保留选择", async () => {
        await openBookAction(page, "添加账本");
        const add = page.getByRole("dialog", { name: "新增账本" });
        await add.getByLabel("账本名称", { exact: true }).fill(originalBook);
        await add.getByRole("button", { name: "保存", exact: true }).click();
        await expect(add).toBeHidden();
        await expect(bookSwitcher(page)).toContainText(originalBook);
        await openBookAction(page, "修改账本名称");
        const rename = page.getByRole("dialog", { name: "修改账本名称" });
        await expect(rename.getByLabel("账本名称", { exact: true })).toHaveValue(originalBook);
        await rename.getByLabel("账本名称", { exact: true }).fill(renamedBook);
        await rename.getByRole("button", { name: "保存", exact: true }).click();
        await expect(rename).toBeHidden();
        await expect(bookSwitcher(page)).toContainText(renamedBook);
        await bookSwitcher(page).click();
        await page.getByText("默认账本", { exact: true }).click();
        await expect(bookSwitcher(page)).toContainText("默认账本");
        await bookSwitcher(page).click();
        await page.getByText(renamedBook, { exact: true }).click();
        await expect(bookSwitcher(page)).toContainText(renamedBook);
        await page.reload();
        await expect(bookSwitcher(page)).toContainText(renamedBook);
    });

    const expenseRow = (amount: string) => page.getByRole("button", { name: /三餐/ })
        .filter({ hasText: new RegExp("-" + amount.replace(".", "\\.") + "(?:0)?(?![\\d.])") });

    await test.step("追问金额、显示工具和草稿，确认后只出现一笔支出", async () => {
        await navigate(page, "账单明细", "/bill");
        await expect(page.getByRole("button", { name: /三餐/ })).toHaveCount(0);
        await navigate(page, "AI 记账助手", "/assistant");
        const composer = page.getByRole("textbox", { name: "发送消息" });
        const send = page.getByRole("button", { name: "发送", exact: true });
        const current = page.getByRole("complementary", { name: "本笔记账" });
        const history = page.getByRole("region", { name: "记账对话" });
        const draft = page.getByRole("region", { name: "确认账单草稿" });
        await composer.fill("午饭用支付宝付的");
        await send.click();
        await expect(history.getByText("这笔金额是多少？", { exact: true })).toBeVisible();
        await expect(current).toContainText("待补金额");
        await expect(current).toContainText("支付宝");
        await expect(draft).toBeHidden();
        await current.getByText("本轮工具与执行步骤", { exact: true }).click();
        await expect(current.getByText(/查询可用账户/)).toBeVisible();
        await composer.fill("38.50 元");
        await send.click();
        await expect(draft).toBeVisible();
        await expect(current).toContainText("¥38.50");
        await expect(current).toContainText("三餐");
        expect(count("POST", "/api/ai/confirm")).toBe(0);
        await draft.getByRole("button", { name: "确认并保存" }).click();
        await expect(history.getByText(/账单已保存/)).toBeVisible();
        await expect(current).toContainText("已保存");
        expect(count("POST", "/api/ai/conversation/turn")).toBe(2);
        expect(count("POST", "/api/ai/confirm")).toBe(1);
        await navigate(page, "账单明细", "/bill");
        await expect(expenseRow("38.5")).toHaveCount(1);
        await expenseRow("38.5").click();
        const detail = page.getByRole("region", { name: "账单详情" });
        await expect(detail).toContainText("支付宝");
        await expect(detail).toContainText(/￥38\.5(?:0)?/);
    });

    await test.step("查看余额、修改账单，删除后余额恢复", async () => {
        await navigate(page, "资产", "/asset");
        let asset = await openAsset(page, "支付宝");
        await expect(asset.getByLabel("资产余额", { exact: true })).toHaveValue(/161\.5(?:0)?/);
        await asset.getByRole("button", { name: "删除资产", exact: true }).click();
        await page.getByRole("button", { name: "确定删除资产", exact: true }).click();
        await expect(asset.getByText(/该账户已有账单引用/)).toBeVisible();
        await expect(asset.getByLabel("资产余额", { exact: true })).toHaveValue(/161\.5(?:0)?/);
        await closeAsset(asset);
        await navigate(page, "账单明细", "/bill");
        await expenseRow("38.5").click();
        const detail = page.getByRole("region", { name: "账单详情" });
        await detail.getByText("编辑", { exact: true }).click();
        await detail.getByLabel("账单金额", { exact: true }).fill("40");
        await detail.getByText("完成", { exact: true }).click();
        await expect(expenseRow("40")).toHaveCount(1);
        await expect(detail).toContainText("￥40");
        await navigate(page, "资产", "/asset");
        asset = await openAsset(page, "支付宝");
        await expect(asset.getByLabel("资产余额", { exact: true })).toHaveValue("160");
        await closeAsset(asset);
        await navigate(page, "账单明细", "/bill");
        await expenseRow("40").click();
        await detail.getByText("删除", { exact: true }).click();
        const remove = page.getByRole("dialog", { name: "删除账单" });
        await remove.getByRole("button", { name: "确定", exact: true }).click();
        await expect(remove).toBeHidden();
        await expect(expenseRow("40")).toHaveCount(0);
        await expect(detail).toBeHidden();
        await navigate(page, "资产", "/asset");
        asset = await openAsset(page, "支付宝");
        await expect(asset.getByLabel("资产余额", { exact: true })).toHaveValue("200");
        await closeAsset(asset);
    });

    await test.step("删除测试信用卡、资金账户和账本，刷新后确认结果", async () => {
        for (const name of [renamedCredit, "支付宝"]) {
            const detail = await openAsset(page, name);
            await detail.getByRole("button", { name: "删除资产", exact: true }).click();
            await page.getByRole("button", { name: "确定删除资产", exact: true }).click();
            await expect(detail).toBeHidden();
            await expect(page.getByText(name, { exact: true })).toHaveCount(0);
        }
        await openBookAction(page, "删除账本");
        const remove = page.getByRole("dialog", { name: "删除账本" });
        await expect(remove).toContainText(renamedBook);
        await remove.getByRole("button", { name: "确定删除", exact: true }).click();
        await expect(remove).toBeHidden();
        await expect(bookSwitcher(page)).toContainText("默认账本");
        await page.reload();
        await expect(bookSwitcher(page)).toContainText("默认账本");
        await expect(page.getByText(renamedCredit, { exact: true })).toHaveCount(0);
        await expect(page.getByText("支付宝", { exact: true })).toHaveCount(0);
        await bookSwitcher(page).click();
        await expect(page.getByText(renamedBook, { exact: true })).toHaveCount(0);
        await expect(page.getByRole("button", { name: "删除账本", exact: true })).toHaveCount(0);
    });

    expect(paidEndpoints).toEqual([]);
    expect(browserErrors).toEqual([]);
});

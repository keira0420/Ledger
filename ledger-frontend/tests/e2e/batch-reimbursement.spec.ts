import { randomUUID } from "node:crypto";
import { expect, test } from "@playwright/test";

test("出差垫付和分摊先确认，另开对话登记公司到账", async ({ page }) => {
    const key = randomUUID();
    const user = `batch_e2e_${key.replaceAll("-", "")}`;
    const password = `E2e!${key}`;
    const paidPaths: string[] = [];
    const pageErrors: string[] = [];
    page.on("pageerror", error => pageErrors.push(error.message));
    page.on("request", request => {
        const path = new URL(request.url()).pathname;
        if (["/api/ai/parse", "/api/ai/monthly-report", "/api/bill/ai/parse"].includes(path)) paidPaths.push(path);
    });
    await page.goto("/register");
    await page.getByLabel("账号", { exact: true }).fill(user);
    await page.getByLabel("密码", { exact: true }).fill(password);
    await page.getByLabel("确认密码", { exact: true }).fill(password);
    await page.getByRole("button", { name: /创建账号/ }).click();
    await expect(page).toHaveURL(/\/login$/);
    await page.getByLabel("账号", { exact: true }).fill(user);
    await page.getByLabel("密码", { exact: true }).fill(password);
    await page.getByRole("button", { name: /登录我的账本/ }).click();
    await expect(page).toHaveURL(/\/assistant$/);

    await page.getByRole("menuitem", { name: "资产", exact: true }).click();
    for (const account of ["支付宝", "微信", "招商银行卡"]) {
        await page.getByRole("button", { name: "新增资产", exact: true }).click();
        const form = page.getByRole("dialog").filter({ hasText: "新增资产" });
        await form.getByText("资金", { exact: true }).click();
        await form.getByLabel("资产图标", { exact: true }).fill("material-symbols:wallet");
        await form.getByLabel("资产名称", { exact: true }).fill(account);
        await form.getByLabel("资产余额", { exact: true }).fill("1000");
        await form.getByRole("button", { name: "确定", exact: true }).click();
        await expect(form).toBeHidden();
    }

    await page.getByRole("menuitem", { name: "AI 记账助手", exact: true }).click();
    await page.getByRole("button", { name: "多笔与报销", exact: true }).click();
    const batch = page.getByRole("region", { name: "多笔记账与报销", exact: true });
    const draft = batch.getByRole("region", { name: "多笔草稿" });
    const composer = batch.getByRole("textbox", { name: "发送消息" });
    const send = batch.getByRole("button", { name: "发送", exact: true });
    const confirm = batch.getByRole("button", { name: "确认并保存", exact: true });
    await batch.getByRole("button", { name: "填入出差垫付示例" }).click();
    await send.click();
    await expect(draft).toContainText("4 个事项");
    await expect(draft).toContainText("报销待到账");
    await expect(confirm).toBeDisabled();
    await composer.fill("晚饭我该出45，之后再给小王。");
    await send.click();
    await expect(confirm).toBeEnabled();
    await confirm.click();
    await expect(batch.getByText(/已保存 2 笔流水/)).toBeVisible();

    await batch.getByRole("button", { name: "新对话" }).click();
    await expect(draft).toBeHidden();
    await batch.getByRole("button", { name: "查看待结算" }).click();
    const pending = batch.getByRole("region", { name: "账本待结算事项" });
    await expect(pending).toContainText("午饭报销");
    await expect(pending).toContainText("晚饭待付");
    await composer.fill("午饭报销86元到账招商银行卡了。");
    await send.click();
    await expect(draft).toContainText("收至 招商银行卡");
    await expect(draft).toContainText("关联 午饭报销");
    await expect(confirm).toBeEnabled();
    await confirm.click();
    await expect(batch.getByText(/已保存 1 笔流水/)).toBeVisible();

    await batch.getByRole("button", { name: "新对话" }).click();
    await batch.getByRole("button", { name: "查看待结算" }).click();
    await expect(pending).toContainText("晚饭待付");
    await expect(pending).not.toContainText("午饭报销");
    expect(pageErrors).toEqual([]);
    expect(paidPaths).toEqual([]);
});

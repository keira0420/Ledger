<template>
    <div class="assistant-page">
        <div v-if="store.booksLoading" class="loading"><n-spin /></div>
        <n-alert v-else-if="store.booksError" type="error">
            {{ store.booksError }} <n-button text type="primary" @click="store.loadBooks()">重试</n-button>
        </n-alert>
        <n-empty v-else-if="!store.books.length" description="请在顶部打开「账本管理」，然后选择「添加账本」。" />
        <LedgerBatchPanel v-else-if="batchOpen && bookId" :key="bookId" :book-id="bookId"
            @close="batchOpen = false" @saved="loadBudget" />
        <div v-else class="assistant-grid">
            <section class="chat-region" aria-labelledby="ledger-assistant-title">
                <n-alert v-if="pageError" type="error" class="page-message" closable @close="pageError = ''">{{ pageError }}</n-alert>
                <n-card class="panel chat-panel">
                    <div class="chat-header">
                        <h1 id="ledger-assistant-title">AI 记账助手</h1>
                        <n-space>
                            <n-button size="small" :disabled="busy || voiceStage !== 'idle'" @click="batchOpen = true">多笔与报销</n-button>
                            <n-button size="small" :disabled="busy || voiceStage !== 'idle'" @click="startNewDialogue">新对话</n-button>
                        </n-space>
                    </div>
                    <div class="chat-toolbar">
                        <n-radio-group v-model:value="type" :disabled="busy || voiceStage !== 'idle'" aria-label="账单类型">
                            <n-radio-button v-for="item in types" :key="item" :value="item">{{ item }}</n-radio-button>
                        </n-radio-group>
                    </div>
                    <div v-if="dialogueTurns.length || savedEntry" ref="chatStream" class="chat-stream" role="region" aria-label="记账对话" tabindex="0">
                        <ol class="dialogue-turns" aria-label="已完成的对话轮次">
                            <li v-for="(turn, index) in dialogueTurns" :key="index">
                                <div class="message user-message">
                                    <span class="speaker">你</span>
                                    <p class="bubble">{{ turn.text }}</p>
                                </div>
                                <div class="message assistant-message">
                                    <span class="assistant-mark" aria-hidden="true">L</span>
                                    <div class="message-body">
                                        <span class="speaker">Ledger</span>
                                        <p class="bubble">{{ turn.reply }}</p>
                                    </div>
                                </div>
                            </li>
                        </ol>
                        <div v-if="savedEntry" class="message assistant-message saved-reply">
                            <span class="assistant-mark" aria-hidden="true">L</span>
                            <div class="message-body">
                                <span class="speaker">Ledger</span>
                                <p class="bubble">账单已保存。可到账单明细查看。</p>
                            </div>
                        </div>
                    </div>
                    <div v-else class="message assistant-message welcome-message">
                        <span class="assistant-mark" aria-hidden="true">L</span>
                        <div class="message-body">
                            <span class="speaker">Ledger</span>
                            <p class="bubble">告诉我这笔账的情况。缺少金额或账户时，我会接着问。</p>
                        </div>
                    </div>
                    <p class="sr-only" role="status">{{ announcement }}</p>

                    <section v-if="draft" class="draft-card" aria-labelledby="ledger-draft-title">
                        <div class="draft-header">
                            <h2 id="ledger-draft-title" ref="draftHeading">确认账单草稿</h2>
                            <span>待确认</span>
                        </div>
                        <p v-if="type !== '转账' && draft.billCategoryId === null" class="hint">请在下方选择分类。</p>
                        <n-form label-placement="top" class="draft-form" :disabled="busy">
                            <div class="fields">
                                <n-form-item label="金额（元）" label-for="ledger-draft-amount">
                                    <n-input v-model:value="draft.amount" placeholder="0.00"
                                        :input-props="{ id: 'ledger-draft-amount', inputmode: 'decimal', 'aria-label': '金额（元）' }" />
                                </n-form-item>
                                <n-form-item v-if="type === '转账'" label="手续费（从转账金额中扣除）" label-for="ledger-draft-fee">
                                    <n-input v-model:value="draft.transferFee" :input-props="{ id: 'ledger-draft-fee', inputmode: 'decimal' }" />
                                </n-form-item>
                                <n-form-item v-if="type !== '收入'" :label="type === '转账' ? '转出账户' : '付款账户'">
                                    <n-select v-model:value="draft.outAssetId" :options="assetOptions" :aria-label="type === '转账' ? '转出账户' : '付款账户'" />
                                </n-form-item>
                                <n-form-item v-if="type !== '支出'" :label="type === '转账' ? '转入账户' : '收款账户'">
                                    <n-select v-model:value="draft.inAssetId" :options="assetOptions" :aria-label="type === '转账' ? '转入账户' : '收款账户'" />
                                </n-form-item>
                                <n-form-item v-if="type !== '转账'" label="消费 / 收入分类">
                                    <n-select v-model:value="draft.billCategoryId" :options="categoryOptions" aria-label="消费 / 收入分类" />
                                </n-form-item>
                                <n-form-item label="账单时间（北京时间）" label-for="ledger-draft-time">
                                    <input id="ledger-draft-time" v-model="localBillTime" type="datetime-local" step="1" :disabled="busy" class="native-input" />
                                </n-form-item>
                            </div>
                            <n-form-item label="备注" label-for="ledger-draft-remark">
                                <n-input v-model:value="draft.remark" :maxlength="255" :input-props="{ id: 'ledger-draft-remark' }" />
                            </n-form-item>
                        </n-form>
                        <n-alert v-if="draftError" type="warning" role="alert">{{ draftError }}</n-alert>
                        <p v-if="dialogue && text.trim()" class="hint">发送或清空输入框里的文字后，可以确认保存。</p>
                        <div class="actions">
                            <n-button :disabled="busy || voiceStage !== 'idle'" @click="discardDraft">放弃草稿</n-button>
                            <n-button type="primary" :loading="saving" :disabled="busy || voiceStage !== 'idle' || Boolean(dialogue && text.trim())" @click="save">确认并保存</n-button>
                        </div>
                    </section>

                    <div class="composer">
                        <div v-if="transactionReply?.choices.length" class="dialogue-choices" role="group" aria-label="可用账户">
                            <n-button v-for="choice in transactionReply.choices" :key="choice.id" size="small" secondary
                                :disabled="!canSend || !!text.trim()" @click="chooseDialogueAccount(choice.name)">{{ choice.name }}</n-button>
                        </div>
                        <div class="input-heading">
                            <label for="ledger-text">发送消息</label>
                            <div class="voice-actions">
                                <n-button v-if="voiceStage === 'recording'" size="small" type="warning" @click="stopVoice">停止并转写</n-button>
                                <n-button v-else size="small" secondary :disabled="busy || voiceStage !== 'idle' || !voiceSupported"
                                    @click="startVoice">语音输入</n-button>
                                <n-button v-if="voiceWorking" size="small" text @click="cancelVoice">取消</n-button>
                            </div>
                        </div>
                        <n-input ref="composerInput" v-model:value="text" type="textarea" :maxlength="1000" show-count
                            :input-props="{ id: 'ledger-text', onKeydown: sendWithEnter }" :disabled="busy"
                            :autosize="{ minRows: 2, maxRows: 8 }" :placeholder="dialoguePlaceholder" />
                        <n-alert v-if="dialogueError" type="warning" class="dialogue-error" role="alert">{{ dialogueError }}</n-alert>
                        <p v-if="!voiceSupported" class="hint">{{ voiceUnavailable }}</p>
                        <p v-else-if="voiceWorking" class="voice-status" role="status">{{ voiceMessage }}</p>
                        <n-alert v-if="voiceError" type="warning" class="voice-review">{{ voiceError }}</n-alert>
                        <div v-if="voiceStage === 'review'" class="voice-review">
                            <label for="ledger-transcript">核对语音转写</label>
                            <p class="hint">核对金额和账户，可以直接修改下面的文字。</p>
                            <n-input v-model:value="voiceText" type="textarea" :maxlength="1000" show-count
                                :input-props="{ id: 'ledger-transcript' }" :autosize="{ minRows: 2, maxRows: 5 }" />
                            <div class="actions">
                                <n-button size="small" @click="cancelVoice">放弃转写</n-button>
                                <n-button size="small" type="primary" secondary :disabled="!voiceText.trim()" @click="useTranscript">使用这段文字</n-button>
                            </div>
                        </div>
                        <div class="actions">
                            <n-button v-if="!dialogue && !draft" :disabled="busy || voiceStage !== 'idle' || !canDraft" @click="manualDraft">手动填写</n-button>
                            <n-button type="primary" :loading="dialogueBusy" :disabled="!canSend || !text.trim()"
                                @click="sendDialogue()">发送</n-button>
                        </div>
                        <p v-if="contextReady && !assets.length" class="hint">
                            记账需要收付款账户。<router-link class="account-link" to="/asset">去资产页新增账户</router-link>
                        </p>
                        <div class="rule-questions" role="group" aria-label="常见记账规则">
                            <span>查规则</span>
                            <n-button v-for="question in ruleQuestions" :key="question" size="small" secondary
                                :disabled="!canSend" @click="sendDialogue(question, { keepText: true })">{{ question }}</n-button>
                        </div>
                    </div>
                </n-card>
            </section>

            <aside class="context-region" aria-labelledby="ledger-context-title">
                <n-card class="panel context-panel">
                    <div class="context-header">
                        <h2 id="ledger-context-title">本笔记账</h2>
                        <n-tag size="small" round :type="summaryStatusTone">{{ summaryStatus }}</n-tag>
                    </div>
                    <dl class="context-facts">
                        <div class="amount-fact"><dt>{{ type }}金额</dt><dd>{{ summaryAmount }}</dd></div>
                        <div v-if="type !== '收入'"><dt>{{ type === '转账' ? '转出账户' : '付款账户' }}</dt><dd>{{ summaryOutAccount }}</dd></div>
                        <div v-if="type !== '支出'"><dt>{{ type === '转账' ? '转入账户' : '收款账户' }}</dt><dd>{{ summaryInAccount }}</dd></div>
                        <div v-if="type === '转账'"><dt>手续费</dt><dd>{{ summaryFee }}</dd></div>
                        <div v-else><dt>分类</dt><dd>{{ summaryCategory }}</dd></div>
                    </dl>
                    <details v-if="latestReply?.sources.length" class="dialogue-details">
                        <summary>参考规则（Ledger 本地规则库）</summary>
                        <div v-for="source in latestReply.sources" :key="source.id" class="rule-source">
                            <b>{{ source.title }}</b>
                            <p>{{ source.text }}</p>
                        </div>
                    </details>
                    <details v-if="latestReply?.trace.length" class="dialogue-details">
                        <summary>本轮工具与执行步骤</summary>
                        <ol>
                            <li v-for="step in latestReply.trace" :key="step.action">{{ actionLabels[step.action] ?? step.action }}（{{ planningLabels[step.source] }}）</li>
                        </ol>
                    </details>
                </n-card>
            </aside>

            <n-card title="月度收支总结" class="panel report-region">
                    <div class="report-actions"><input v-model="month" type="month" aria-label="月报月份" :max="currentMonth" :disabled="busy" class="native-input" />
                        <n-button type="primary" secondary :loading="reporting" :disabled="busy || !bookId" @click="generateReport">生成月报</n-button></div>
                    <p class="hint">按自然月统计。净支出 = 支出 − 当月到账退款 + 转账手续费；转账本金不计入收支。</p>
                    <n-alert v-if="reportError" type="warning">{{ reportError }}</n-alert>
                    <template v-if="report">
                        <n-alert v-if="report.warning" type="warning">{{ report.warning }}</n-alert>
                        <div class="totals">
                            <div>收入<strong>¥{{ money(report.facts.current.income) }}</strong></div>
                            <div>净支出<strong>¥{{ money(report.facts.current.netExpense) }}</strong></div>
                            <div>结余<strong>¥{{ money(report.facts.current.balance) }}</strong></div>
                        </div>
                        <p class="hint">上月：收入 ¥{{ money(report.facts.previous.income) }} / 净支出 ¥{{ money(report.facts.previous.netExpense) }} · 本月 {{ report.facts.current.entries }} 笔流水</p>
                        <div class="source">{{ report.source === 'AI' ? 'AI 解读' : report.source === 'EMPTY' ? '暂无账单' : '系统基础统计' }}{{ report.cached ? ' · 使用缓存' : '' }}</div>
                        <p class="overview">{{ report.narrative.overview }}</p>
                        <ul><li v-for="(item, i) in report.narrative.observations" :key="`o${i}`">{{ item }}</li></ul>
                        <ul><li v-for="(item, i) in report.narrative.suggestions" :key="`s${i}`">{{ item }}</li></ul>
                        <div v-if="report.facts.topCategories.length" class="category-list"><span>主要消费分类（支出原额）</span>
                            <div v-for="item in report.facts.topCategories" :key="item.category"><span>{{ item.category }}</span><strong>¥{{ money(item.amount) }}</strong></div>
                        </div>
                        <p class="hint">生成于 {{ report.generatedAt }}。AI 文字仅供参考，请以账单统计为准。</p>
                    </template>
                    <n-empty v-else description="选择月份，查看真实收支统计与 AI 解读" />
            </n-card>
            <n-card title="预算提醒" class="panel budget-region">
                <div class="budget-heading"><span class="hint">{{ budgetPeriod }}</span><n-button text :disabled="busy" @click="loadBudget">刷新</n-button></div>
                <n-alert v-if="budgetError" type="warning">{{ budgetError }}</n-alert>
                <div v-for="(item, i) in budgetItems" :key="i" class="budget-item">
                    <div class="budget-heading"><strong>{{ item.name }}</strong><n-tag size="small" :type="budgetColor(item.level)">{{ budgetLabel(item.level) }}</n-tag></div>
                    <p>{{ item.message }}</p>
                    <n-progress v-if="item.limit !== null && item.limit > 0" type="line" :percentage="Math.min(100, Math.round(item.used / item.limit * 100))" :show-indicator="false" :status="item.level === 'EXCEEDED' ? 'error' : 'default'" />
                    <p class="hint">已用 ¥{{ money(item.used) }} / {{ item.limit === null ? '未设置上限' : `预算 ¥${money(item.limit)}` }}</p>
                </div>
                <p class="hint">使用账本的当前预算周期，达到 80% 提醒，用完或超支时预警。保存账单后自动刷新。</p>
            </n-card>
        </div>
    </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from "vue";
import type { InputInst } from "naive-ui";
import { aiGet, aiPost, type BillType, type BudgetItem, type DialogueReply, type Draft, type Report } from "@/apis/ai";
import { useStore } from "@/stores/store";
import { useVoiceDraft } from "./voice";
import LedgerBatchPanel from "./LedgerBatchPanel.vue";

const store = useStore();
const bookId = computed(() => store.bookId);
const batchOpen = ref(false);
const types: BillType[] = ["支出", "收入", "转账"];
const ruleQuestions = ["手续费怎么扣？", "退款怎么记？"];
const type = ref<BillType>("支出");
const text = ref("");
const composerInput = ref<InputInst | null>(null);
const chatStream = ref<HTMLElement | null>(null);
const draftHeading = ref<HTMLElement | null>(null);
const { stage: voiceStage, transcript: voiceText, error: voiceError, supported: voiceSupported,
    working: voiceWorking, start: startVoice, stop: stopVoice, cancel: cancelVoice } = useVoiceDraft();
const voiceMessage = computed(() => voiceStage.value === "requesting" ? "等待麦克风权限…"
    : voiceStage.value === "recording" ? "正在录音，最长 20 秒。" : "正在本机转写…");
const voiceUnavailable = window.isSecureContext ? "当前浏览器无法录音，仍可以输入文字。"
    : "浏览器需要通过 HTTPS 或本机地址开启麦克风。当前可用文字输入。";
function useTranscript() {
    if (!voiceText.value.trim()) return;
    text.value = voiceText.value.trim();
    cancelVoice();
    void nextTick(() => composerInput.value?.focus());
}
const saving = ref(false);
const reporting = ref(false);
const dialogueBusy = ref(false);
const dialogue = ref<DialogueReply | null>(null);
const transactionReply = ref<DialogueReply | null>(null);
const dialogueTurns = ref<{ text: string; reply: string }[]>([]);
const dialogueError = ref("");
const actionLabels: Record<string, string> = {
    LOOKUP_ACCOUNTS: "查询可用账户", LOOKUP_CATEGORIES: "查询账单分类", RETRIEVE_RULES: "检索记账规则",
    COLLECT_FIELDS: "合并本轮字段", ASK_AMOUNT: "追问金额", ASK_OUT_ACCOUNT: "追问付款或转出账户",
    ASK_IN_ACCOUNT: "追问收款或转入账户", SHOW_GUIDANCE: "说明记账规则", PREPARE_DRAFT: "整理草稿"
};
const planningLabels = { RULES: "本地规划", POLICY: "固定约束", MODEL: "模型规划", RULE_FALLBACK: "本地回退" };
const busy = computed(() => saving.value || reporting.value || dialogueBusy.value);
const pageError = ref("");
const draftError = ref("");
const savedEntry = ref<{ draft: Draft; reply: DialogueReply | null } | null>(null);
const contextReady = ref(false);
const assets = ref<{ id: number; assetName: string }[]>([]);
const categories = ref<{ id: number; billCategoryName: string }[]>([]);
const canDraft = computed(() => contextReady.value && assets.value.length > 0);
const canSend = computed(() => contextReady.value && !busy.value && voiceStage.value === "idle");
const assetOptions = computed(() => assets.value.map(a => ({ label: a.assetName, value: a.id })));
const categoryOptions = computed(() => categories.value.map(c => ({ label: c.billCategoryName, value: c.id })));
const draft = ref<Draft | null>(null);
const localBillTime = ref("");
const currentMonth = new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit" }).format(new Date());
const month = ref(currentMonth);
const report = ref<Report | null>(null);
const reportError = ref("");
const budgetItems = ref<BudgetItem[]>([]);
const budgetPeriod = ref("");
const budgetError = ref("");
let generation = 0;
let dialogueEpoch = 0;
const dialoguePlaceholder = computed(() => {
    switch (transactionReply.value?.step ?? dialogue.value?.step) {
        case "AMOUNT": return "例如：38.50 元";
        case "OUT_ACCOUNT": case "IN_ACCOUNT": return "输入完整账户名，例如：支付宝";
        case "READY": return "例如：金额改成 28 元，或付款账户改成招商银行卡";
        case "GUIDANCE": return "可以接着补充这笔账，或继续问规则";
        default: return type.value === "支出" ? "例如：用支付宝吃午饭花了 38.50 元"
            : type.value === "收入" ? "例如：工资 4500 元到账招商银行卡" : "例如：从支付宝转 50 元到招商银行卡";
    }
});
const money = (value: number) => Number(value ?? 0).toFixed(2);
function previewMoney(value: number | string | null | undefined, empty: string) {
    return value == null || value === "" || !Number.isFinite(Number(value)) ? empty : `¥${money(Number(value))}`;
}

const latestReply = computed(() => dialogue.value ?? savedEntry.value?.reply);
const summaryDraft = computed(() => draft.value ?? savedEntry.value?.draft);
const summaryAmount = computed(() =>
    previewMoney(summaryDraft.value ? summaryDraft.value.amount : transactionReply.value?.amount, "待填写"));
const summaryFee = computed(() =>
    previewMoney(summaryDraft.value ? summaryDraft.value.transferFee : transactionReply.value?.transferFee, "—"));
const summaryOutAccount = computed(() => (summaryDraft.value
    ? assetOptions.value.find(item => item.value === summaryDraft.value?.outAssetId)?.label
    : transactionReply.value?.outAccount) || "待选择");
const summaryInAccount = computed(() => (summaryDraft.value
    ? assetOptions.value.find(item => item.value === summaryDraft.value?.inAssetId)?.label
    : transactionReply.value?.inAccount) || "待选择");
const summaryCategory = computed(() =>
    categoryOptions.value.find(item => item.value === summaryDraft.value?.billCategoryId)?.label ?? "待确认");
const summaryStatus = computed(() => {
    if (draft.value) return "待确认";
    if (savedEntry.value) return "已保存";
    switch (transactionReply.value?.step) {
        case "AMOUNT": return "待补金额";
        case "OUT_ACCOUNT": case "IN_ACCOUNT": return "待补账户";
        default: return dialogue.value?.step === "GUIDANCE" ? "规则问答" : "待输入";
    }
});
const summaryStatusTone = computed<"default" | "warning" | "success">(() => {
    if (savedEntry.value) return "success";
    return ["待补金额", "待补账户", "待确认"].includes(summaryStatus.value) ? "warning" : "default";
});
const announcement = computed(() => {
    if (dialogueBusy.value) return "正在处理这条消息";
    if (savedEntry.value) return "账单已保存";
    return dialogueTurns.value[dialogueTurns.value.length - 1]?.reply ?? "";
});
const errorText = (e: any) => e?.message || "请求失败，请稍后重试";
const budgetColor = (level: string): "error" | "warning" | "success" | "default" =>
    level === "EXCEEDED" ? "error" : ["WARNING", "REACHED"].includes(level) ? "warning" : level === "NORMAL" ? "success" : "default";
const budgetLabel = (level: string) => ({ EXCEEDED: "已超支", REACHED: "已用完", WARNING: "接近上限", NORMAL: "正常", UNSET: "未设置" }[level] || level);

async function loadBudget() {
    if (!bookId.value) return;
    const selected = bookId.value;
    budgetError.value = "";
    try {
        const data = await aiGet("budget-alerts", { bookId: selected });
        if (bookId.value !== selected) return;
        budgetItems.value = data.items;
        budgetPeriod.value = `${data.periodStart} 至 ${data.periodEnd}（不含）`;
    } catch (e) { if (bookId.value === selected) budgetError.value = errorText(e); }
}

watch([bookId, type], async () => {
    const version = ++generation;
    draft.value = null; savedEntry.value = null; draftError.value = ""; contextReady.value = false;
    assets.value = []; categories.value = []; pageError.value = "";
    if (!bookId.value) return;
    try {
        const data = await aiGet("context", { bookId: bookId.value, type: type.value });
        if (version !== generation) return;
        assets.value = data.assets; categories.value = data.categories;
        contextReady.value = true;
    } catch (e) { if (version === generation) pageError.value = errorText(e); }
}, { immediate: true });
watch(bookId, () => {
    report.value = null; reportError.value = ""; budgetItems.value = []; budgetPeriod.value = ""; void loadBudget();
}, { immediate: true });
watch(month, () => { report.value = null; reportError.value = ""; });
watch([dialogueTurns, savedEntry], () => {
    if (chatStream.value) chatStream.value.scrollTop = chatStream.value.scrollHeight;
}, { flush: "post" });
watch(draftHeading, heading => heading?.scrollIntoView({ block: "nearest", inline: "nearest" }), { flush: "post" });

function endDialogue(book: number, billType: BillType, sessionId: string) {
    void aiPost("conversation/cancel", { bookId: book, type: billType, sessionId }).catch(() => {
        // A disconnected session also expires server-side.
    });
}

function resetDialogue(book: number, billType: BillType, { keepTurns = false } = {}) {
    dialogueEpoch++;
    if (dialogue.value) endDialogue(book, billType, dialogue.value.sessionId);
    dialogue.value = null;
    transactionReply.value = null;
    if (!keepTurns) dialogueTurns.value = [];
    dialogueError.value = "";
}

function cancelDialogue() {
    resetDialogue(bookId.value, type.value);
    draft.value = null;
    savedEntry.value = null;
    draftError.value = "";
    text.value = "";
}

function startNewDialogue() {
    cancelDialogue();
    void nextTick(() => composerInput.value?.focus());
}

function discardDraft() {
    if (dialogue.value) cancelDialogue();
    else {
        draft.value = null;
        draftError.value = "";
    }
}

watch([bookId, type], ([nextBook], [oldBook, oldType]) => {
    if (dialogue.value || nextBook !== oldBook) text.value = "";
    resetDialogue(oldBook, oldType);
    cancelVoice();
});
onBeforeUnmount(() => resetDialogue(bookId.value, type.value));

function sendWithEnter(event: KeyboardEvent) {
    if (event.key !== "Enter" || event.shiftKey || event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    void sendDialogue();
}

async function sendDialogue(inputText = text.value, { keepText = false } = {}) {
    const input = inputText.trim();
    if (!input || !canSend.value) return;
    const epoch = dialogueEpoch;
    const book = bookId.value;
    const billType = type.value;
    dialogueBusy.value = true;
    dialogueError.value = "";
    draftError.value = "";
    try {
        const response: DialogueReply = await aiPost("conversation/turn", {
            bookId: book, type: billType, text: input,
            sessionId: dialogue.value?.sessionId, revision: dialogue.value?.revision
        });
        if (epoch !== dialogueEpoch) {
            endDialogue(book, billType, response.sessionId);
            return;
        }
        dialogue.value = response;
        const turns = savedEntry.value ? [] : dialogueTurns.value.slice(-7);
        savedEntry.value = null;
        const reply = response.draft
            ? (draft.value ? "已更新草稿，请再次核对。" : "账单草稿已生成，请核对后确认保存。")
            : response.message;
        dialogueTurns.value = [...turns, { text: input, reply }];
        if (!keepText) text.value = "";
        if (response.step !== "GUIDANCE") transactionReply.value = response;
        const preview = response.draft;
        if (preview) {
            localBillTime.value = preview.billTime.replace(" ", "T");
            draft.value = { ...preview, amount: String(preview.amount),
                transferFee: preview.transferFee === null ? null : String(preview.transferFee) };
        } else if (response.step !== "GUIDANCE") {
            draft.value = null;
        }
    } catch (e) {
        if (epoch === dialogueEpoch) dialogueError.value = errorText(e);
    } finally {
        dialogueBusy.value = false;
    }
}

function chooseDialogueAccount(name: string) {
    const label = type.value === "转账" ? (transactionReply.value?.step === "OUT_ACCOUNT" ? "转出账户为" : "转入账户为") : "";
    void sendDialogue(label + name);
}

function manualDraft() {
    if (!bookId.value) return;
    if (savedEntry.value) resetDialogue(bookId.value, type.value);
    const now = new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit" }).format(new Date());
    localBillTime.value = now.replace(" ", "T");
    draft.value = { requestId: crypto.randomUUID(), bookId: bookId.value, type: type.value,
        amount: "", transferFee: type.value === "转账" ? "0" : null, billTime: now, remark: "",
        inAssetId: null, outAssetId: null, billCategoryId: null };
    draftError.value = ""; savedEntry.value = null;
}

async function save() {
    if (busy.value || voiceStage.value !== "idle" || !draft.value || (dialogue.value && text.value.trim())) return;
    const version = generation;
    const amountPattern = /^(?:0|[1-9]\d{0,7})(?:\.\d{1,2})?$/;
    if (!amountPattern.test(draft.value.amount) || Number(draft.value.amount) <= 0) {
        draftError.value = "请输入大于 0、最多两位小数的金额"; return;
    }
    if (!localBillTime.value) { draftError.value = "请选择账单时间"; return; }
    if (type.value !== "转账" && draft.value.billCategoryId === null) {
        draftError.value = "请在草稿中选择账单分类"; return;
    }
    saving.value = true; draftError.value = "";
    const billTime = localBillTime.value.replace("T", " ");
    const confirmed = { ...draft.value, billTime: billTime.length === 16 ? billTime + ":00" : billTime };
    try {
        await aiPost("confirm", confirmed);
        if (version !== generation) return;
        savedEntry.value = { draft: confirmed, reply: dialogue.value };
        resetDialogue(bookId.value, type.value, { keepTurns: true });
        draft.value = null; text.value = ""; report.value = null;
        await loadBudget();
    } catch (e) { if (version === generation) draftError.value = errorText(e); }
    finally { saving.value = false; }
}

async function generateReport() {
    if (busy.value || !bookId.value) return;
    const version = generation;
    reporting.value = true; reportError.value = "";
    try {
        const result = await aiPost("monthly-report", { bookId: bookId.value, month: month.value });
        if (version === generation) report.value = result;
    }
    catch (e) { if (version === generation) reportError.value = errorText(e); }
    finally { reporting.value = false; }
}

</script>

<style scoped>
.assistant-page {
    --ledger-muted: #52665b;
    --ledger-line: #dce6df;
    --ledger-neutral: #f3f7f4;
    --ledger-highlight: #e5f2ea;
    --ledger-accent: #205e4a;
    --ledger-on-accent: #fff;
    max-width: 1280px;
    margin: auto;
}
:global(.dark) .assistant-page {
    --ledger-muted: #a8bdb0;
    --ledger-line: #394a40;
    --ledger-neutral: #202b24;
    --ledger-highlight: #253c32;
    --ledger-accent: #a8e2c6;
    --ledger-on-accent: #17392b;
}
.assistant-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(245px, 30%); align-items: start; gap: 20px; }
.chat-region, .context-region, .report-region, .budget-region { min-width: 0; }
.page-message { margin-bottom: 16px; }
.panel { border-radius: 16px; }
.chat-header, .context-header, .draft-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px 14px; }
.chat-header { padding-bottom: 15px; border-bottom: 1px solid var(--ledger-line); }
.chat-header h1 { font-size: clamp(21px, 2.5vw, 28px); line-height: 1.25; font-weight: 700; }
.chat-toolbar { margin-top: 13px; }
.chat-stream { max-height: min(46vh, 390px); overflow-y: auto; margin: 18px 0; padding: 3px 4px 3px 2px; }
.dialogue-turns { display: grid; gap: 14px; list-style: none; padding: 0; margin: 0; }
.dialogue-turns li { display: grid; gap: 14px; min-width: 0; }
.message { min-width: 0; }
.assistant-message { display: flex; gap: 9px; align-items: flex-start; }
.message-body, .user-message { display: flex; flex-direction: column; align-items: flex-start; gap: 4px; min-width: 0; }
.user-message { align-items: flex-end; }
.speaker, .hint { color: var(--ledger-muted); font-size: 13px; line-height: 1.6; }
.assistant-mark {
    display: grid;
    place-items: center;
    flex: 0 0 30px;
    height: 30px;
    border-radius: 9px;
    background: var(--ledger-accent);
    color: var(--ledger-on-accent);
    font-weight: 700;
    margin-top: 3px;
}
.bubble { padding: 8px 12px; border-radius: 5px 13px 13px; background: var(--ledger-neutral); white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.65; }
.user-message .bubble { max-width: min(86%, 480px); background: var(--ledger-highlight); border-radius: 13px 5px 13px 13px; }
.welcome-message { margin: 18px 0; }
.dialogue-turns:not(:empty) + .saved-reply { margin-top: 14px; }
.saved-reply .bubble { background: var(--ledger-highlight); }
.draft-card { padding: 14px; margin-bottom: 18px; border-radius: 12px; border: 1px solid var(--ledger-line); background: var(--ledger-neutral); }
.draft-header h2, .context-header h2 { font-size: 16px; font-weight: 650; }
.draft-header span { color: var(--ledger-muted); font-size: 13px; }
.draft-card > .hint { margin-top: 7px; }
.composer { border-top: 1px solid var(--ledger-line); padding-top: 13px; }
.composer > .hint { margin-top: 9px; }
.rule-questions, .dialogue-choices { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.rule-questions { margin-top: 13px; font-size: 13px; color: var(--ledger-muted); }
.dialogue-choices { margin-bottom: 9px; }
.dialogue-error { margin-top: 9px; }
.account-link { color: var(--ledger-accent); text-decoration: underline; text-underline-offset: 3px; }
.context-facts { display: grid; gap: 0; margin-top: 12px; }
.context-facts > div { display: flex; justify-content: space-between; gap: 10px; padding: 10px 0; border-bottom: 1px solid var(--ledger-line); }
.context-facts dt { color: var(--ledger-muted); flex-shrink: 0; }
.context-facts dd { text-align: right; font-weight: 650; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.context-facts .amount-fact { display: grid; gap: 3px; padding: 12px 14px; border: 0; border-radius: 11px; background: var(--ledger-highlight); }
.amount-fact dd { text-align: left; color: var(--ledger-accent); font-size: clamp(19px, 2.2vw, 24px); }
.dialogue-details { font-size: 13px; overflow-wrap: anywhere; border-bottom: 1px solid var(--ledger-line); }
.dialogue-details summary { cursor: pointer; padding: 10px 0; }
.dialogue-details summary:focus-visible, .chat-stream:focus-visible { outline: 2px solid var(--ledger-accent); outline-offset: 2px; border-radius: 4px; }
.rule-source { margin: 0 0 11px; line-height: 1.65; }
.rule-source p { margin-top: 3px; color: var(--ledger-muted); }
.dialogue-details ol { list-style: decimal; padding-left: 24px; margin: 0 0 10px; line-height: 1.7; }
.input-heading, .voice-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.input-heading { justify-content: space-between; margin-bottom: 7px; }
.input-heading label, .voice-review label { font-weight: 600; }
.voice-status { color: var(--ledger-accent); margin-top: 10px; }
.voice-review { margin-top: 10px; border-left: 2px solid var(--ledger-accent); padding: 10px 12px; background: var(--ledger-neutral); }
.voice-review .hint { margin: 3px 0 8px; }
.actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: 8px 12px; margin-top: 12px; }
.draft-form { margin-top: 12px; }
.draft-form :deep(.n-form-item) { min-width: 0; }
.fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 18px; }
.native-input { width: 100%; padding: 7px 12px; border: 1px solid #9996; border-radius: 4px; background: transparent; color: inherit; color-scheme: light dark; }
.report-actions { display: flex; align-items: center; gap: 14px; }
.report-actions input { width: auto; }
.totals { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; margin: 22px 0 15px; }
.totals strong { display: block; font-size: 22px; margin-top: 6px; font-variant-numeric: tabular-nums; }
.source { margin-top: 20px; color: var(--ledger-accent); font-weight: 600; }
.overview { line-height: 1.9; }
ul { padding-left: 20px; line-height: 1.9; list-style: disc; }
.budget-heading, .category-list div { display: flex; justify-content: space-between; gap: 10px; align-items: center; }
.budget-item { padding: 18px 0; border-bottom: 1px solid #9993; }
.budget-item p { margin: 9px 0; }
.category-list { margin-top: 22px; }
.category-list div { padding: 10px 0; border-bottom: 1px solid #9992; }
.loading { padding: 50px; text-align: center; }
.sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
@media (min-width: 761px) { .assistant-page { padding-inline-end: 44px; } }
@media (max-width: 1020px) { .assistant-grid { grid-template-columns: minmax(0, 1fr); gap: 14px; } }
@media (max-width: 760px) {
    .chat-panel :deep(> .n-card__content), .context-panel :deep(> .n-card__content) { padding: 14px; }
    .assistant-page :deep(.n-button), .assistant-page :deep(.n-radio-button) { min-height: 44px; }
    .assistant-page :deep(textarea), .native-input { font-size: 16px; }
    .dialogue-details summary { min-height: 44px; }
    .report-actions { flex-wrap: wrap; }
}
@media (max-width: 480px) { .fields { grid-template-columns: 1fr; } .totals strong { font-size: 17px; } }
</style>

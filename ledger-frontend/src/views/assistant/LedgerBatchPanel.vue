<template>
    <section class="batch" aria-labelledby="batch-title">
        <n-card>
            <header class="batch-header">
                <div>
                    <h1 id="batch-title">多笔记账与报销</h1>
                    <p class="muted">按实际付款、已收回款和待结算事项整理。</p>
                </div>
                <div class="actions">
                    <n-button :disabled="!!busy" @click="reset">新对话</n-button>
                    <n-button :disabled="!!busy" @click="$emit('close')">返回单笔记账</n-button>
                </div>
            </header>

            <ol v-if="messages.length" class="messages" aria-label="多笔记账对话">
                <li v-for="(message, index) in messages" :key="index">
                    <p class="user">{{ message.text }}</p>
                    <p class="reply">{{ message.reply }}</p>
                </li>
            </ol>
            <div v-else class="actions examples">
                <n-button secondary @click="text = sample">填入出差垫付示例</n-button>
                <n-button secondary @click="send('还有哪些待结算事项？')">查看待结算</n-button>
            </div>

            <div class="composer">
                <div class="input-header">
                    <label for="batch-text">发送消息</label>
                    <n-button v-if="voice.stage.value === 'recording'" :disabled="!!busy" @click="voice.stop()">停止并转写</n-button>
                    <n-button v-else :disabled="!!busy || !voice.supported || voice.stage.value !== 'idle'" @click="voice.start()">语音输入</n-button>
                </div>
                <n-input v-model:value="text" type="textarea" :maxlength="1000" show-count
                    :input-props="{ id: 'batch-text' }" :disabled="!!busy" :autosize="{ minRows: 2, maxRows: 7 }"
                    placeholder="例如：午饭我用支付宝付了126，小李微信转回40，午饭剩下86已提交公司报销还没到账。" />
                <n-alert v-if="voice.error.value" type="warning">{{ voice.error.value }}</n-alert>
                <p v-if="voice.working.value" class="muted" role="status">正在处理录音，可先核对转写再发送。</p>
                <div v-if="voice.stage.value === 'review'" class="voice-review">
                    <label for="batch-voice">核对语音转写</label>
                    <n-input v-model:value="voice.transcript.value" type="textarea" :input-props="{ id: 'batch-voice' }" />
                    <div class="actions">
                        <n-button @click="voice.cancel()">取消</n-button>
                        <n-button @click="useVoice">使用这段文字</n-button>
                    </div>
                </div>
                <div class="actions send">
                    <n-button type="primary" :loading="busy === 'turn'"
                        :disabled="!!busy || voice.stage.value !== 'idle' || !text.trim()" @click="send(text)">发送</n-button>
                </div>
            </div>

            <n-alert v-if="error" type="error" role="alert">{{ error }}</n-alert>
            <n-alert v-if="saved" type="success" role="status">{{ saved }}</n-alert>

            <section v-if="result?.items.length" class="review" aria-label="多笔草稿">
                <header class="batch-header">
                    <h2>{{ saved ? '本次已保存' : '核对草稿' }}</h2>
                    <span class="muted">{{ result.items.length }} 个事项</span>
                </header>
                <div class="totals">
                    <div>流出<strong>{{ money(result.totals.out) }}</strong></div>
                    <div>流入<strong>{{ money(result.totals.in) }}</strong></div>
                    <div>净流出<strong>{{ money(result.totals.net) }}</strong></div>
                    <div>本次待收 / 待付<strong>{{ money(result.totals.pendingIn) }} / {{ money(result.totals.pendingOut) }}</strong></div>
                </div>
                <ol class="items">
                    <li v-for="item in result.items" :key="item.entry.id" class="item">
                        <div class="batch-header">
                            <strong>{{ item.entry.label }}</strong>
                            <strong>{{ money(item.entry.amount) }}</strong>
                        </div>
                        <p class="muted">{{ item.entry.kind === 'CLAIM' && item.entry.submitted === false ? '待提交报销' : kinds[item.entry.kind] }}
                            <template v-if="item.entry.person"> · {{ item.entry.person }}</template>
                            <template v-if="item.entry.outAccount"> · 付自 {{ item.entry.outAccount }}</template>
                            <template v-if="item.entry.inAccount"> · 收至 {{ item.entry.inAccount }}</template>
                            · {{ item.entry.date }}
                        </p>
                        <p v-if="item.entry.origin || item.target">关联 {{ item.entry.origin || item.target?.label }}</p>
                        <p v-if="item.missing.length" class="needs">待补 {{ item.missing.join('、') }}</p>
                        <div v-if="!saved && !item.target && item.candidates.length > 1" class="actions">
                            <n-button v-for="candidate in item.candidates" :key="candidate.id" :disabled="!!busy"
                                @click="send(candidate.label, item.entry.id, candidate.id)">
                                {{ candidate.label }} · {{ candidate.date }} · {{ money(candidate.remaining) }}
                            </n-button>
                        </div>
                    </li>
                </ol>
                <n-button v-if="!saved" type="primary" :loading="busy === 'save'"
                    :disabled="!!busy || !result.ready || !!text.trim() || voice.stage.value !== 'idle'" @click="confirm">
                    确认并保存
                </n-button>
            </section>

            <section v-if="result?.pending.length" class="review" aria-label="账本待结算事项">
                <h2>账本待结算</h2>
                <ul class="items">
                    <li v-for="item in result.pending" :key="item.id" class="item">
                        <strong>{{ item.label }}</strong>
                        <p class="muted">{{ item.date }} · 剩余 {{ money(item.remaining) }}</p>
                    </li>
                </ul>
            </section>
            <details v-if="result?.sources.length || result?.tools.length" class="review">
                <summary>规则来源与工具步骤</summary>
                <p v-for="source in result?.sources" :key="source.id"><strong>{{ source.title }}</strong> {{ source.text }}</p>
                <p v-if="result?.interpretation">本轮解析：{{ interpretationLabels[result.interpretation] }}</p>
                <p v-if="result?.tools.length">{{ result.tools.map(tool => toolLabels[tool] || tool).join(' → ') }}</p>
            </details>
        </n-card>
    </section>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { aiPost } from "@/apis/ai";
import { useVoiceDraft } from "./voice";

const props = defineProps<{ bookId: number }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const kinds = {
    EXPENSE: "已发生支出", REPAYMENT: "已收分摊回款", REIMBURSEMENT: "报销已到账", SHARE_PAYMENT: "已付个人分摊",
    TRANSFER: "账户互转", REFUND: "商家退款", CLAIM: "报销待到账", RECEIVABLE: "待收", PAYABLE: "待付", REJECTION: "报销驳回",
};
const toolLabels: Record<string, string> = {
    LOOKUP_ACCOUNTS: "查找账户", LOOKUP_PENDING: "查找原结算事项", LOOKUP_EXPENSE: "查找原支出",
    RETRIEVE_RULES: "检索记账规则", LOOKUP_TIMEOUT: "查询超时",
};
const interpretationLabels = { LOCAL: "本地规则", MODEL: "模型拆分", MODEL_UNAVAILABLE: "模型解析未完成" };
type Target = { id: string; label: string; date: string; remaining: number };
type Reply = {
    sessionId: string; revision: number; ready: boolean; message: string; pending: Target[]; tools: string[];
    interpretation?: keyof typeof interpretationLabels;
    totals: { out: number; in: number; net: number; pendingIn: number; pendingOut: number };
    sources: { id: string; title: string; text: string }[];
    items: { entry: { id: string; label: string; kind: keyof typeof kinds; amount: number | null;
        date: string; person: string | null; origin: string | null; submitted: boolean | null;
        outAccount: string | null; inAccount: string | null };
        missing: string[]; candidates: Target[]; target: Target | null }[];
};
const sample = "昨天午饭我用支付宝付了126，小李微信转回40，午饭剩下86已提交公司报销还没到账，晚饭小王付的。";
const text = ref("");
const busy = ref<"turn" | "save" | "">("");
const result = ref<Reply>();
const messages = ref<{ text: string; reply: string }[]>([]);
const error = ref("");
const saved = ref("");
const voice = useVoiceDraft();

function money(value: number | null) { return value == null ? "待确认" : `¥${Number(value).toFixed(2)}`; }
function reset() {
    voice.cancel();
    text.value = "";
    result.value = undefined;
    messages.value = [];
    error.value = "";
    saved.value = "";
}
function useVoice() {
    text.value = voice.transcript.value.trim();
    voice.cancel();
}
function failure(problem: unknown) {
    const detail = problem as { message?: unknown } | undefined;
    error.value = typeof detail?.message === "string" ? detail.message : "请求失败，请重试。";
}
async function send(message: string, itemId?: string, targetId?: string) {
    if (!message.trim() || busy.value || voice.stage.value !== "idle") return;
    const previous = saved.value ? undefined : result.value;
    busy.value = "turn";
    error.value = "";
    try {
        const response: Reply = await aiPost("batch/turn", {
            bookId: props.bookId, sessionId: previous?.sessionId, revision: previous?.revision,
            text: message.trim(), itemId, targetId,
        });
        result.value = response;
        saved.value = "";
        messages.value.push({ text: message, reply: response.message });
        text.value = "";
    } catch (problem) { failure(problem); }
    finally { busy.value = ""; }
}
async function confirm() {
    const current = result.value;
    if (!current?.ready || busy.value || text.value.trim() || voice.stage.value !== "idle") return;
    busy.value = "save";
    error.value = "";
    try {
        const response = await aiPost("batch/confirm", { bookId: props.bookId, sessionId: current.sessionId, revision: current.revision });
        saved.value = response.newBills ? `已保存 ${response.newBills} 笔流水及相关结算事项。可到账单明细核对。` : "已保存结算事项。";
        emit("saved");
    } catch (problem) { failure(problem); }
    finally { busy.value = ""; }
}
</script>

<style scoped>
.batch { max-width: 960px; margin: 0 auto; }
.batch-header,.input-header,.actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.batch-header,.input-header { justify-content: space-between; }
h1 { font-size: 1.55rem; margin: 0; }
h2 { font-size: 1.12rem; margin: 0; }
p { margin: 4px 0; }
.muted { color: var(--n-text-color); opacity: .82; }
.composer,.review,.messages,.examples,.voice-review { margin: 16px 0; }
.composer,.voice-review { display: grid; gap: 8px; }
.send { justify-content: flex-end; }
.messages,.items { list-style: none; padding: 0; }
.messages { max-height: 300px; overflow-y: auto; }
.messages li,.item { border-bottom: 1px solid var(--n-border-color); padding: 10px 0; overflow-wrap: anywhere; }
.user { font-weight: 600; }
.reply { margin-top: 6px; }
.needs { font-weight: 600; }
.totals { display: grid; grid-template-columns: repeat(auto-fit, minmax(126px, 1fr)); gap: 10px; margin-top: 12px; }
.totals div { border: 1px solid var(--n-border-color); border-radius: 8px; padding: 10px; }
.totals strong { display: block; margin-top: 4px; }
summary { cursor: pointer; font-weight: 600; }
@media (max-width: 600px) {
    .actions :deep(.n-button), .input-header :deep(.n-button) { min-height: 44px; }
}
</style>

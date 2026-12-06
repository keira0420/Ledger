<template>
    <n-modal
        :auto-focus="false"
        :show="showModal"
        :closable="!submitting"
        :mask-closable="!submitting"
        :close-on-esc="!submitting"
        class="w-[calc(100vw-32px)] xl:w-500px lg:w-500px"
        display-directive="show"
        preset="card"
        @close="closeModal"
    >
        <template #header>
            <div class="flex items-end justify-between">
                <div class="flex items-end gap-2">
                    <span class="font-bold text-base xl:text-lg lg:text-lg">资产信息</span>

                    <n-button v-if="assetInfo" :disabled="canInput || submitting" size="small" text @click="canInput = true">
                        <div v-show="!canInput" class="flex items-center gap-1">
                            <span class="text-xs xl:text-sm lg:text-sm">修改</span>
                            <Icon height="1rem" icon="fluent:edit-48-regular" width="1rem"/>
                        </div>
                    </n-button>
                </div>
            </div>
        </template>

        <template #default>
            <n-alert v-if="formError" type="warning" role="alert" class="mb-3">{{ formError }}</n-alert>
            <n-spin v-if="loading" />
            <n-form v-if="assetInfo" :model="assetInfo" :disabled="submitting">
                <div class="flex flex-col gap-4">
                    <!-- 资产类型 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">资产类型</div>
                        <div class="flex-1 overflow-x-auto overflow-y-hidden">
                            <n-radio-group
                                v-model:value="assetInfo.type"
                                class="min-w-max"
                                name="assetTypeGroup"
                                size="medium"
                            >
                                <n-radio-button
                                    v-for="typeName in ['信用卡', '充值', '投资理财', '资金']"
                                    :key="typeName"
                                    :disabled="true"
                                    :label="typeName"
                                    :value="typeName"
                                    size="medium"
                                >
                                    <span>{{ typeName }}</span>
                                </n-radio-button>
                            </n-radio-group>
                        </div>
                    </div>

                    <!-- 资产图标 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">资产图标</div>
                        <div class="flex flex-col sm:flex-row sm:items-center gap-2 flex-1">
                            <n-input
                                v-model:value="assetInfo.svg"
                                :disabled="!canInput"
                                class="w-full sm:flex-1 xl:w-240px lg:w-240px"
                                size="medium"
                            />
                            <div class="flex items-center gap-2">
                                <n-button :disabled="!canInput" secondary size="small" @click="openIconPicker">
                                    选择图标
                                </n-button>
                                <Icon
                                    :icon="assetInfo.svg || 'icon-park-outline:tag'"
                                    class="text-primary shrink-0"
                                    height="24"
                                />
                            </div>
                        </div>
                    </div>

                    <!-- 资产名称 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">资产名称</div>
                        <div class="flex-1">
                            <n-input
                                v-model:value="assetInfo.assetName"
                                :input-props="{ 'aria-label': '资产名称' }"
                                :disabled="!canInput"
                                class="w-full xl:w-240px lg:w-240px"
                                size="medium"
                            />
                        </div>
                    </div>

                    <!-- 资产余额/欠款 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">
                            {{ assetInfo.type === '信用卡' ? '当前欠款' : '资产余额' }}
                        </div>
                        <div class="flex-1">
                            <n-input-number
                                v-model:value="assetInfo.balance"
                                :input-props="{ 'aria-label': assetInfo.type === '信用卡' ? '当前欠款' : '资产余额' }"
                                :disabled="!canInput"
                                :show-button="false"
                                :validator="validateAssetBalance"
                                class="w-full xl:w-240px lg:w-240px"
                                size="medium"
                            >
                                <template #prefix>￥</template>
                            </n-input-number>
                        </div>
                    </div>

                    <!-- 计入资产总额 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">计入资产总额</div>
                        <div class="flex-1">
                            <n-switch
                                v-model:value="assetInfo.inTotal"
                                :disabled="!canInput"
                                size="medium"
                            />
                        </div>
                    </div>

                    <!-- 信用卡额外字段 -->
                    <template v-if="assetInfo.type === '信用卡'">
                        <n-divider class="my-1">账单设置</n-divider>

                        <div
                            class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                            <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">总额度</div>
                            <div class="flex-1">
                                <n-input-number
                                    v-model:value="assetInfo.quota"
                                    :input-props="{ 'aria-label': '总额度' }"
                                    :disabled="!canInput"
                                    :min="0"
                                    :show-button="false"
                                    class="w-full xl:w-240px lg:w-240px"
                                    size="medium"
                                >
                                    <template #prefix>￥</template>
                                </n-input-number>
                            </div>
                        </div>

                        <div
                            class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                            <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">出账日</div>
                            <div class="flex-1">
                                <n-input-number
                                    v-model:value="assetInfo.billDate"
                                    :disabled="!canInput"
                                    :max="31"
                                    :min="1"
                                    class="w-full xl:w-240px text-center lg:w-240px"
                                    size="medium"
                                >
                                    <template #prefix>每月</template>
                                    <template #suffix>日</template>
                                </n-input-number>
                            </div>
                        </div>

                        <div
                            class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                            <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">还款日</div>
                            <div class="flex-1">
                                <n-input-number
                                    v-model:value="assetInfo.repayDate"
                                    :disabled="!canInput"
                                    :max="31"
                                    :min="1"
                                    class="w-full xl:w-240px text-center lg:w-240px"
                                    size="medium"
                                >
                                    <template #prefix>每月</template>
                                    <template #suffix>日</template>
                                </n-input-number>
                            </div>
                        </div>
                    </template>

                    <n-button
                        v-if="canInput"
                        :loading="submitting"
                        :disabled="submitting"
                        class="w-full"
                        type="primary"
                        @click="applyChanges"
                    >
                        <span>确定</span>
                    </n-button>
                    <n-popconfirm v-else positive-text="确定删除资产" @positive-click="deleteCurrentAsset">
                        <template #trigger>
                            <n-button secondary type="error" :disabled="submitting">删除资产</n-button>
                        </template>
                        删除「{{ assetInfo.assetName }}」？有账单引用的账户会保留。
                    </n-popconfirm>
                </div>
            </n-form>
        </template>
    </n-modal>
    <IconifyPicker v-model:show="showIconPicker" v-on:select="handleIconSelected"/>
</template>

<script lang="ts" setup>
import {ref, watch} from "vue";
import type {Asset, AssetGetAssetResponse} from "@/interface";
import {getAssetApi} from "@/apis";
import {useMessage} from "naive-ui";
import {Icon} from "@iconify/vue";
import IconifyPicker from "@/components/custom/IconifyPicker/index.vue";
import {assetAmountError} from "@/views/asset/amount";

const props = defineProps<{
    showModal: boolean;
    assetId: number;
    submitChanges: (before: Asset, changed: Asset) => Promise<void>;
    removeAsset: (id: number) => Promise<void>;
}>();

const assetInfo = ref<Asset>();
const original = ref<Asset>();
const showIconPicker = ref(false);
const canInput = ref(false);
const loading = ref(false);
const submitting = ref(false);
const formError = ref("");

watch([() => props.showModal, () => props.assetId], async ([visible, id], _, onCleanup) => {
    assetInfo.value = undefined;
    original.value = undefined;
    canInput.value = false;
    formError.value = "";
    loading.value = Boolean(visible && id);
    if (!visible || !id) return;
    let active = true;
    onCleanup(() => { active = false; });
    try {
        const response: AssetGetAssetResponse = await getAssetApi({id});
        if (!active) return;
        original.value = response.asset;
        assetInfo.value = {...response.asset};
    } catch {
        if (active) formError.value = "资产详情加载失败，请关闭后重试。";
    } finally {
        if (active) loading.value = false;
    }
});

function validateAssetBalance(value: number) {
    if (assetInfo.value === undefined) return false;
    if (assetInfo.value.type === "信用卡" && value > 0) return false;
    return !(assetInfo.value.type !== "信用卡" && value < 0);
}

const emit = defineEmits<{ "update:showModal": [show: boolean] }>();

function closeModal() {
    emit("update:showModal", false);
    canInput.value = false;
    showIconPicker.value = false;
}

const message = useMessage();

async function applyChanges() {
    const before = original.value;
    if (submitting.value || !assetInfo.value || !before) return;
    const asset = {...assetInfo.value, assetName: assetInfo.value.assetName?.trim()};
    const credit = asset.type === "信用卡";
    if (!asset.assetName) {
        formError.value = "请填写资产名称。";
        return;
    }
    if (asset.balance !== before.balance) {
        const field = credit ? "当前欠款" : "资产余额";
        formError.value = !Number.isFinite(asset.balance) ? `请填写${field}。`
            : !validateAssetBalance(asset.balance) ? (credit ? "当前欠款请填 0 或负数。" : "资产余额不能为负数。")
                : assetAmountError(asset.balance, field, credit);
        if (formError.value) return;
    }
    if (credit && asset.quota !== before.quota) {
        formError.value = Number.isFinite(asset.quota) ? assetAmountError(asset.quota, "总额度") : "请填写总额度。";
        if (formError.value) return;
    }
    if (credit && (["billDate", "repayDate"] as const).some(key =>
        asset[key] !== before[key] && (!Number.isInteger(asset[key]) || asset[key] < 1 || asset[key] > 31))) {
        formError.value = "出账日和还款日须在 1 到 31 之间。";
        return;
    }
    submitting.value = true;
    formError.value = "";
    try {
        await props.submitChanges(before, asset);
        closeModal();
        message.success("修改成功！");
    } catch (error) {
        formError.value = (error as {message?: string} | null)?.message || "修改资产失败，已保留填写内容。";
    } finally {
        submitting.value = false;
    }
}

async function deleteCurrentAsset() {
    if (submitting.value || !assetInfo.value) return;
    submitting.value = true;
    formError.value = "";
    try {
        await props.removeAsset(assetInfo.value.id);
        closeModal();
        message.success("资产已删除");
    } catch (error) {
        formError.value = (error as {message?: string} | null)?.message || "删除资产失败，请重试。";
    } finally {
        submitting.value = false;
    }
}

function openIconPicker() {
    if (!canInput.value) return;
    showIconPicker.value = true;
}

function handleIconSelected(iconName: string) {
    if (!assetInfo.value) return;
    assetInfo.value.svg = iconName;
}
</script>

<style lang="scss" scoped>
/* 这版不再依赖 FormItemContainer，因此不需要 option-container 的固定宽度了 */
</style>

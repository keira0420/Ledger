<template>
    <n-modal
        :auto-focus="false"
        :show="showModal"
        :closable="!submitting"
        :mask-closable="!submitting"
        :close-on-esc="!submitting"
        class="w-[calc(100vw-32px)] xl:w-500px lg:w-1/2"
        display-directive="show"
        preset="card"
        @close="closeModal"
    >
        <template #header>
            <span class="text-base xl:text-lg font-bold lg:text-lg">新增资产</span>
        </template>

        <template #default>
            <n-form :model="assetInfo" :disabled="submitting">
                <div class="flex flex-col gap-4">
                    <!-- 资产类型 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">资产类型</div>
                        <div class="flex-1 overflow-x-auto overflow-y-hidden no-scrollbar">
                            <n-radio-group
                                v-model:value="assetInfo.type"
                                class="min-w-max"
                                name="assetTypeGroup"
                                size="medium"
                            >
                                <n-radio-button
                                    v-for="typeName in ['信用卡', '充值', '投资理财', '资金']"
                                    :key="typeName"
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
                                v-model:value.trim="assetInfo.svg"
                                :input-props="{ 'aria-label': '资产图标' }"
                                class="w-full sm:flex-1 xl:w-240px lg:w-240px"
                                size="medium"
                            />
                            <div class="flex items-center gap-2">
                                <n-button secondary size="small" :disabled="submitting" @click="openIconPicker">
                                    选择图标
                                </n-button>
                                <Icon
                                    :icon="assetInfo.svg || 'icon-park-outline:tag'"
                                    class="text-info shrink-0"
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
                                class="w-full xl:w-240px lg:w-240px"
                                size="medium"
                            />
                        </div>
                    </div>

                    <!-- 资产余额/欠款 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">
                            {{ balanceLabel }}
                        </div>
                        <div class="flex-1">
                            <n-input-number
                                v-model:value="assetInfo.balance"
                                :input-props="{ 'aria-label': balanceLabel, 'aria-describedby': assetInfo.type === '信用卡' ? 'new-asset-balance-hint' : undefined }"
                                :show-button="false"
                                :validator="validateAssetBalance"
                                class="w-full xl:w-240px lg:w-240px"
                                size="medium"
                            >
                                <template #prefix>￥</template>
                            </n-input-number>
                            <p v-if="assetInfo.type === '信用卡'" id="new-asset-balance-hint" class="mt-1 text-sm">
                                无欠款填 0。有欠款填负数，例如 -500。
                            </p>
                        </div>
                    </div>

                    <!-- 计入资产总额 -->
                    <div
                        class="flex flex-col xl:flex-row xl:items-center xl:gap-4 lg:flex-row lg:items-center lg:gap-4">
                        <div class="text-sm text-gray-500 xl:w-24 shrink-0 lg:w-24">计入资产总额</div>
                        <div class="flex-1">
                            <n-switch v-model:value="assetInfo.inTotal" size="medium"/>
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
                                    :min="0"
                                    :show-button="false"
                                    class="w-full xl:w-240px"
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
                                    :input-props="{ 'aria-label': '出账日' }"
                                    :precision="0"
                                    :max="31"
                                    :min="1"
                                    class="w-full xl:w-240px lg:w-240px text-center"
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
                                    :input-props="{ 'aria-label': '还款日' }"
                                    :precision="0"
                                    :max="31"
                                    :min="1"
                                    class="w-full xl:w-240px lg:w-240px text-center lg:w-240px"
                                    size="medium"
                                >
                                    <template #prefix>每月</template>
                                    <template #suffix>日</template>
                                </n-input-number>
                            </div>
                        </div>
                    </template>

                    <n-alert v-if="formError" type="warning" role="alert">{{ formError }}</n-alert>
                    <n-button class="w-full" type="primary" :loading="submitting" :disabled="submitting" @click="submitHandler">
                        <span>确定</span>
                    </n-button>
                </div>
            </n-form>
        </template>
    </n-modal>
    <IconifyPicker v-model:show="showIconPicker" v-on:select="handleIconSelected"/>
</template>

<script lang="ts" setup>
import {computed, ref} from "vue";
import {useMessage} from "naive-ui";
import {Icon} from "@iconify/vue";
import IconifyPicker from "@/components/custom/IconifyPicker/index.vue";
import type {NewAsset} from "@/apis/asset";
import {assetAmountError} from "@/views/asset/amount";

const props = defineProps<{
    showModal: boolean;
    submitAsset: (asset: NewAsset) => Promise<void>;
}>();

type AssetForm = { [Field in keyof Required<NewAsset>]: Required<NewAsset>[Field] | null } & { inTotal: boolean };

function emptyAssetForm(): AssetForm {
    return {
        type: null, assetName: "", svg: "", inTotal: true,
        balance: null, quota: null, billDate: null, repayDate: null
    };
}

const assetInfo = ref(emptyAssetForm());
const showIconPicker = ref(false);
const submitting = ref(false);
const formError = ref("");
const balanceLabel = computed(() => assetInfo.value.type === "信用卡" ? "当前欠款" : "资产余额");

function validateAssetBalance(value: number) {
    return assetInfo.value.type === "信用卡" ? value <= 0 : value >= 0;
}

const emit = defineEmits<{ "update:showModal": [show: boolean] }>();

function closeModal() {
    formError.value = "";
    emit("update:showModal", false);
    showIconPicker.value = false;
}

const message = useMessage();

function requireNumber(value: number | null | undefined): value is number {
    return typeof value === "number" && Number.isFinite(value);
}

function billDay(value: number | null | undefined): value is number {
    return requireNumber(value) && Number.isInteger(value) && value >= 1 && value <= 31;
}

async function submitHandler() {
    if (submitting.value) return;
    formError.value = "";
    const { type, balance, inTotal, quota, billDate, repayDate } = assetInfo.value;
    const assetName = assetInfo.value.assetName?.trim();
    const svg = assetInfo.value.svg?.trim();
    if (!type || !svg || !assetName || !requireNumber(balance)) {
        formError.value = !type ? "请选择资产类型。" : !svg ? "请选择资产图标。"
            : !assetName ? "请填写资产名称。" : `请填写${balanceLabel.value}。`;
        return;
    }
    if (!validateAssetBalance(balance)) {
        formError.value = type === "信用卡" ? "无欠款填 0，有欠款请填负数。" : "资产余额不能为负数。";
        return;
    }
    const balanceError = assetAmountError(balance, balanceLabel.value, type === "信用卡");
    if (balanceError) {
        formError.value = balanceError;
        return;
    }

    const asset: NewAsset = { type, assetName, svg, balance, inTotal };
    if (type === "信用卡") {
        if (!requireNumber(quota) || quota < 0 || !billDay(billDate) || !billDay(repayDate)) {
            formError.value = !requireNumber(quota) || quota < 0 ? "请填写大于或等于 0 的总额度。"
                : !billDay(billDate) ? "请填写 1 到 31 之间的出账日。" : "请填写 1 到 31 之间的还款日。";
            return;
        }
        const quotaError = assetAmountError(quota, "总额度");
        if (quotaError) {
            formError.value = quotaError;
            return;
        }
        Object.assign(asset, { quota, billDate, repayDate });
    }

    submitting.value = true;
    try {
        await props.submitAsset(asset);
        assetInfo.value = emptyAssetForm();
        closeModal();
        message.success("添加成功！");
    } catch (error) {
        formError.value = (error as { message?: string } | null)?.message || "添加资产失败，已保留填写内容，请重试。";
    } finally {
        submitting.value = false;
    }
}

function openIconPicker() {
    showIconPicker.value = true;
}

function handleIconSelected(iconName: string) {
    assetInfo.value.svg = iconName;
}
</script>

<style lang="scss" scoped>
/* 隐藏滚动条，但仍可左右滑动 */
:deep(.no-scrollbar) {
    scrollbar-width: none;
    -ms-overflow-style: none;
}

:deep(.no-scrollbar::-webkit-scrollbar) {
    display: none;
    height: 0;
}
</style>

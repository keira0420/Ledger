<template>
    <dark-mode-container class="global-header flex items-center flex-nowrap h-full px-2 overflow-hidden">
        <div v-if="mobile" class="flex items-center flex-1 min-w-0 gap-2">
            <n-dropdown trigger="click" :options="mobileMenu" @select="navigate">
                <n-button quaternary class="header-icon" aria-label="导航菜单">
                    <Icon icon="ri:menu-line" class="text-20px" />
                </n-button>
            </n-dropdown>
            <span class="truncate">{{ route.meta.title }}</span>
        </div>
        <div v-else class="flex items-center flex-1 min-w-0 gap-2">
            <global-logo v-if="showLogo" :show-title="true" :style="{ width: theme.sider.width + 'px' }"
                         class="h-full shrink-0 hidden xl:flex lg:flex" />
            <div v-if="!showHeaderMenu" class="flex items-center flex-1 min-w-0">
                <menu-collapse v-if="showMenuCollape" class="shrink-0" />
                <global-breadcrumb v-if="theme.header.crumb.visible" class="xl:flex lg:flex min-w-0" />
            </div>
            <div v-else :style="{ justifyContent: theme.menu.horizontalPosition }" class="flex items-center flex-1 min-w-0">
                <header-menu class="min-w-0" />
            </div>
        </div>

        <div class="flex items-center gap-2 shrink-0">
            <n-select :value="store.bookId || null" :fallback-option="false" :options="bookOptions"
                      :loading="store.booksLoading" :disabled="store.booksLoading"
                      :placeholder="store.booksError ? '账本加载失败' : '账本管理'"
                      :size="mobile ? 'medium' : 'small'" class="header-books"
                      aria-label="当前账本" @update:value="store.selectBook">
                <template #action>
                    <n-button v-if="store.booksError" block @click.stop="store.loadBooks()">重新加载账本</n-button>
                    <template v-else>
                        <n-button block @click.stop="openAdd">添加账本</n-button>
                        <n-button v-if="activeBook" block class="mt-2" @click.stop="openRename">修改账本名称</n-button>
                        <n-button v-if="store.books.length > 1" block class="mt-2" @click.stop="showDeleteModal = true">
                            删除账本
                        </n-button>
                    </template>
                </template>
            </n-select>
            <div v-if="!mobile" class="flex items-center gap-2 whitespace-nowrap">
                <Icon icon="ri:calendar-2-fill" class="text-16px" />
                <span>{{ nowDate }}</span>
            </div>
            <n-button quaternary class="header-icon" aria-label="退出登录" @click="showExitModal = true">
                <Icon icon="ri:logout-box-r-line" class="text-16px" />
            </n-button>
        </div>
    </dark-mode-container>

    <n-modal v-model:show="showAdd" :mask-closable="false" :close-on-esc="!submitting">
        <n-card :title="editingBookId ? '修改账本名称' : '新增账本'" class="book-dialog" role="dialog"
                :aria-label="editingBookId ? '修改账本名称' : '新增账本'">
            <n-form ref="formRef" :model="model" :rules="rules" @submit.prevent="submitBook">
                <n-form-item label="账本名称" path="title">
                    <n-input v-model:value="model.title" :maxlength="255" :input-props="{ 'aria-label': '账本名称' }"
                             :disabled="submitting" placeholder="例如 日常开支" />
                </n-form-item>
                <template v-if="!editingBookId">
                    <n-form-item label="每月结算起始日" path="beginDate">
                        <n-select v-model:value="model.beginDate" :options="days" :fallback-option="false" :disabled="submitting"
                                  aria-label="每月结算起始日" />
                    </n-form-item>
                    <p class="date-hint">默认每月 1 日。可选 1–28 日，用于划分结算和预算周期。</p>
                </template>
                <div class="dialog-actions">
                    <n-button :disabled="submitting" @click="showAdd = false">取消</n-button>
                    <n-button type="primary" attr-type="submit" :loading="submitting">保存</n-button>
                </div>
            </n-form>
        </n-card>
    </n-modal>

    <n-modal v-model:show="showDeleteModal" :mask-closable="!deleting" :close-on-esc="!deleting">
        <n-card title="删除账本" class="book-dialog" role="dialog" aria-label="删除账本">
            <p>确定删除「{{ activeBook?.title }}」吗？该操作不可恢复。</p>
            <div class="dialog-actions">
                <n-button :disabled="deleting" @click="showDeleteModal = false">取消</n-button>
                <n-button type="error" :loading="deleting" @click="deleteBook">确定删除</n-button>
            </div>
        </n-card>
    </n-modal>

    <n-modal v-model:show="showExitModal">
        <n-card title="退出登录" class="book-dialog" role="dialog" aria-label="退出登录">
            <p>确定退出当前账号？</p>
            <div class="dialog-actions">
                <n-button @click="showExitModal = false">取消</n-button>
                <n-button type="primary" @click="exitLogin">退出登录</n-button>
            </div>
        </n-card>
    </n-modal>
</template>

<script lang="ts" setup>
import {computed, onMounted, reactive, ref} from "vue";
import {useRoute, useRouter} from "vue-router";
import {Icon} from "@iconify/vue";
import {useMessage, type FormInst} from "naive-ui";
import {DarkModeContainer} from "@/components";
import {useRouteStore, useThemeStore} from "@/store";
import {storage} from "@/utils";
import type {GlobalHeaderProps} from "@/interface";
import {useStore} from "@/stores/store";
import GlobalLogo from "../GlobalLogo/index.vue";
import {GlobalBreadcrumb, HeaderMenu, MenuCollapse} from "./components";
import {dateToString, now} from "@/utils/dateComputer";
import {addBookApi, deleteBookApi, renameBookApi} from "@/apis/book";
import {EnumStorageKey} from "@/enum";

defineProps<GlobalHeaderProps & { mobile: boolean }>();

const route = useRoute();
const router = useRouter();
const message = useMessage();
const theme = useThemeStore();
const store = useStore();
const routeStore = useRouteStore();
const nowDate = dateToString(now()).split(" ")[0];
const mobileMenu = computed(() => routeStore.rawRoutes.map(item => ({ label: item.meta.title, key: item.path })));
const bookOptions = computed(() => store.books.map(book => ({ value: book.id, label: book.title })));
const activeBook = computed(() => store.books.find(book => book.id === store.bookId));
const showExitModal = ref(false);
const showAdd = ref(false);
const editingBookId = ref<number | null>(null);
const showDeleteModal = ref(false);
const submitting = ref(false);
const deleting = ref(false);
const formRef = ref<FormInst | null>(null);
const model = reactive({ title: "", beginDate: 1 });
const days = Array.from({ length: 28 }, (_, i) => ({ label: `${i + 1} 日`, value: i + 1 }));
const rules = {
    title: { required: true, whitespace: true, message: "请输入账本名称", trigger: ["input", "blur"] }
};

onMounted(() => {
    store.$reset();
    void store.loadBooks();
});

function navigate(path: string) {
    void router.push(path);
}

function exitLogin() {
    storage.remove(EnumStorageKey.token);
    storage.remove(EnumStorageKey.bookId);
    store.$reset();
    void router.replace({name: "login"});
}

function openAdd() {
    editingBookId.value = null;
    model.title = "";
    model.beginDate = 1;
    showAdd.value = true;
}

function openRename() {
    if (!activeBook.value) return;
    editingBookId.value = activeBook.value.id;
    model.title = activeBook.value.title;
    showAdd.value = true;
}

async function submitBook() {
    if (submitting.value || !formRef.value) return;
    submitting.value = true;
    try {
        await formRef.value.validate();
        const title = model.title.trim();
        if (editingBookId.value) {
            await renameBookApi({id: editingBookId.value, title});
            message.success("账本已改名");
            await store.loadBooks();
        } else {
            await addBookApi({title, beginDate: model.beginDate});
            message.success("账本已创建");
            await store.loadBooks(title);
        }
        showAdd.value = false;
    } catch {
        // The form or request handler shows the error.
    } finally {
        submitting.value = false;
    }
}

async function deleteBook() {
    if (deleting.value || !activeBook.value || store.books.length <= 1) return;
    const id = activeBook.value.id;
    deleting.value = true;
    try {
        await deleteBookApi({id});
        store.books = store.books.filter(book => book.id !== id);
        store.selectBook(store.bookId);
        showDeleteModal.value = false;
        message.success("账本已删除");
    } catch {
        // The request handler shows the error.
    } finally {
        deleting.value = false;
    }
}
</script>

<style scoped>
.header-books { width: 200px; }
.book-dialog { width: min(420px, calc(100% - 32px)); }
.date-hint { color: var(--n-text-color); opacity: .78; font-size: 13px; margin: -8px 0 18px; }
.dialog-actions { display: flex; justify-content: flex-end; gap: 10px; margin-top: 18px; }
@media (max-width: 760px) {
    .header-books { width: min(146px, 40vw); }
    .header-icon { width: 44px; height: 44px; }
    .book-dialog :deep(.n-button) { min-height: 44px; }
    .book-dialog :deep(.n-input__input-el) { font-size: 16px; }
}
</style>

<template>
    <AdminLayout
        :fixed-footer="theme.footer.fixed"
        :fixed-header-and-tab="theme.fixedHeaderAndTab"
        :header-height="theme.header.height"
        :min-width="theme.layout.minWidth"
        :mode="mode"
        :sider-collapse="app.siderCollapse"
        :sider-collapsed-width="siderCollapsedWidth"
        :sider-visible="siderVisible && !mobile"
        :sider-width="siderWidth"
        :tab-height="theme.tab.height"
        :tab-visible="theme.tab.visible && !mobile"
    >
        <template #header>
            <global-header v-bind="headerProps" :mobile="mobile"/>
        </template>
        <template #tab>
            <global-tab/>
        </template>
        <template #sider>
            <global-sider/>
        </template>
        <global-content/>
        <!--        <template #footer>-->
        <!--            <global-footer/>-->
        <!--        </template>-->
    </AdminLayout>
    <setting-drawer v-if="!mobile"/>
</template>

<script lang="ts" setup>
import {AdminLayout} from "@soybeanjs/vue-materials";
import {useMediaQuery} from "@vueuse/core";
import "@soybeanjs/vue-materials/dist/style.css";
import {useAppStore, useThemeStore} from "@/store";
import {useBasicLayout} from "@/composables";
import {GlobalContent, GlobalHeader, GlobalSider, GlobalTab, SettingDrawer} from "../common";

const app = useAppStore();
const theme = useThemeStore();
const {mode, headerProps, siderVisible, siderWidth, siderCollapsedWidth} = useBasicLayout();
const mobile = useMediaQuery("(max-width: 760px)");
</script>
<style scoped></style>

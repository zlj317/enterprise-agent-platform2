<template>
  <!-- 根路由出口：ConfigProvider 使 Element Plus 分页、确认框等控件跟随语言切换。 -->
  <el-config-provider :locale="elementLocale">
    <router-view />
  </el-config-provider>
</template>

<script setup lang="ts">
/** 根组件仅绑定语言配置，具体鉴权和页面渲染仍由路由与业务组件负责。 */
import { elementLocale } from './i18n'
</script>

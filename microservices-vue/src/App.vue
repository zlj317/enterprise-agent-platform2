<template>
  <!-- Element Plus 控件与 Vue I18n 使用同一个响应式语言状态。 -->
  <el-config-provider :locale="elementLocale">
    <router-view />
  </el-config-provider>
</template>

<script setup lang="ts">
import { elementLocale } from './i18n'
</script>

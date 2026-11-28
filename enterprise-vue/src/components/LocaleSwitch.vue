<template>
  <!-- 语言切换采用原生下拉框，确保 Element Plus 全局语言变化时按钮仍可操作。 -->
  <el-select :model-value="current" :aria-label="t('common.language')" class="locale-switch" @change="changeLocale">
    <el-option value="zh-CN" label="简体中文" />
    <el-option value="en" label="English" />
  </el-select>
</template>

<script setup lang="ts">
/** 顶栏通用语言切换组件，两个控制台可复用同一交互契约。 */
import { computed } from 'vue'
import { i18n } from '../i18n'
import { useI18n } from 'vue-i18n'
import { setLocale } from '../i18n'
import type { AppLocale } from '@shared/locales'

/** 当前语言来自响应式 i18n 实例，切换后菜单与页面同步更新。 */
const { t } = useI18n()
const current = computed(() => i18n.global.locale.value as AppLocale)

/** 仅接受受支持的语言代码，非法值直接忽略。 */
function changeLocale(value: AppLocale): void {
  if (value === 'zh-CN' || value === 'en') setLocale(value)
}
</script>

<style scoped>
/* 限定宽度防止不同语言选项撑大顶栏用户信息区域。 */
.locale-switch { width: 118px; }
</style>

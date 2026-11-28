<template>
  <el-tag :type="tagType" effect="light" size="small">{{ label || translatedLabel }}</el-tag>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'

// 调用方传入原始状态码，也可以额外提供更易读的显示文案。
const props = defineProps<{ value?: any; label?: string }>()
/** 优先显示调用方标签，否则将稳定状态码翻译为当前界面语言。 */
const { t } = useI18n()
const translatedLabel = computed(() => {
  const code = String(props.value ?? '').toUpperCase()
  return t(`status.${code}`, t('status.UNKNOWN'))
})
/** 将后端生命周期或健康状态码映射为统一、精简的 Element Plus 颜色语义。 */
const tagType = computed(() => {
  const value = String(props.value ?? '').toUpperCase()
  // 成功、就绪或在线状态使用绿色；数字 1 同时兼容常见的启用标记。
  if (['SUCCESS', 'READY', 'DONE', 'PASSED', 'HEALTHY', 'APPROVED', 'ONLINE', 'UP', '1'].includes(value)) return 'success'
  // 失败、拒绝和禁用状态使用红色。
  if (['FAILED', 'CANCELLED', 'BLOCKED', 'REJECTED', 'DOWN', 'ERROR', '0'].includes(value)) return 'danger'
  // 运行中或等待处理的状态使用琥珀色，以提示关注但不表示已经失败。
  if (['RUNNING', 'PARSING', 'INDEXING', 'CREATED', 'PENDING', 'DRAFT', 'WAIT_TOOL', 'INIT'].includes(value)) return 'warning'
  if (['PAUSED', 'PARSED', 'PARTIAL_SUCCESS', 'DEGRADED', 'SENSITIVE'].includes(value)) return 'info'
  return 'info'
})
</script>

<template>
  <div class="page-header">
    <div>
      <h1 class="page-title">{{ title }}</h1>
      <p class="page-subtitle">{{ subtitle }}</p>
    </div>
    <!-- 可选操作插槽承载页面专属按钮，避免共享页头组件耦合具体业务操作。 -->
    <div v-if="$slots.actions" class="page-actions">
      <slot name="actions" />
    </div>
  </div>
</template>

<script setup lang="ts">
// 每个工作区都必须提供标题；副标题用于在标题下方展示简洁的页面说明。
defineProps<{ title: string; subtitle?: string }>()
</script>

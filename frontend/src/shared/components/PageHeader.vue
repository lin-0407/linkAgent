<script setup lang="ts">
/**
 * 页头的宽度跟随父容器，便于和下方的列表或表单对齐。
 */
defineProps<{
  /** 页面标题，渲染为 h1（一级路由每页只能有一个） */
  title: string
  /** 一句话说明这个页面能做什么 */
  description?: string
}>()
</script>

<template>
  <header class="page-header">
    <div class="page-header-main">
      <h1 class="page-header-title">{{ title }}</h1>
      <p v-if="description" class="page-header-description">{{ description }}</p>
    </div>
    <div v-if="$slots.actions" class="page-header-actions">
      <slot name="actions" />
    </div>
  </header>
</template>

<style scoped>
.page-header {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--s3) var(--s5);
  margin-bottom: var(--s5);
  padding-bottom: var(--s4);
  border-bottom: 1px solid var(--border);
}

.page-header-main {
  min-width: 0;
}

.page-header-title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: clamp(26px, 2.6cqi, 37px);
  font-weight: 670;
  line-height: var(--lh-tight);
  letter-spacing: -0.025em;
}

.page-header-description {
  max-width: 68ch;
  margin: var(--s2) 0 0;
  color: var(--muted);
  font-size: var(--fs-base);
  line-height: 1.55;
}

.page-header-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--s2);
}

@media (max-width: 720px) {
  .page-header {
    align-items: flex-start;
    flex-direction: column;
  }

  .page-header-actions {
    width: 100%;
  }
}
</style>

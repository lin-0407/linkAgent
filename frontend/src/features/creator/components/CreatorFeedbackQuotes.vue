<script setup lang="ts">
import { ChevronDown } from '@lucide/vue'
import type { FeedbackQuote } from '@/features/creator/composables/feedbackQuotes'

defineProps<{ quotes: FeedbackQuote[] }>()
</script>

<template>
  <details v-if="quotes.length" class="feedback-quotes">
    <summary>
      <ChevronDown :size="14" aria-hidden="true" />
      查看观众原文 <span>{{ quotes.length }} 条</span>
    </summary>
    <div class="feedback-quote-list">
      <figure v-for="quote in quotes" :key="quote.ref">
        <figcaption>{{ quote.label }}<template v-if="quote.context"> · {{ quote.context }}</template></figcaption>
        <blockquote>{{ quote.content }}</blockquote>
      </figure>
    </div>
  </details>
</template>

<style scoped>
.feedback-quotes {
  min-width: 0;
  margin-top: 8px;
}

.feedback-quotes summary {
  display: flex;
  align-items: center;
  gap: 5px;
  width: fit-content;
  min-height: 30px;
  border-radius: 4px;
  color: var(--accent);
  font-size: var(--fs-xs);
  font-weight: 600;
  cursor: pointer;
  list-style: none;
}

.feedback-quotes summary::-webkit-details-marker { display: none; }
.feedback-quotes:not([open]) summary svg { transform: rotate(-90deg); }
.feedback-quotes summary span { color: var(--muted); font-weight: 400; }
.feedback-quote-list { display: grid; gap: 9px; margin: 4px 0 6px; }

.feedback-quote-list figure {
  margin: 0;
  padding: 2px 0 2px 11px;
  border-inline-start: 2px solid var(--border);
}

.feedback-quote-list figcaption { margin-bottom: 3px; color: var(--muted); font-size: var(--fs-xs); }
.feedback-quote-list blockquote {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-sm);
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
</style>

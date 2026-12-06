<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { FileCode2, RefreshCw } from '@lucide/vue'
import { errorText } from '@/shared/utils/error'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'
import { listPromptTemplates, updatePromptContent } from '@/features/settings/api/prompts'
import type { PromptTemplate } from '@/features/settings/types/prompts'

const promptTemplates = ref<PromptTemplate[]>([])
const promptLoading = ref(false)
const promptError = ref('')
const promptSavingKey = ref('')
const expandedPromptKey = ref<string | null>(null)
const editingPromptContent = ref('')

const promptGroups = computed(() => {
  const map = new Map<string, PromptTemplate[]>()
  for (const t of promptTemplates.value) {
    const list = map.get(t.scene) || []
    list.push(t)
    map.set(t.scene, list)
  }
  return Array.from(map.entries()).map(([scene, items]) => ({ scene, items }))
})

useAssistantBusinessRefresh(['prompts.'], () => {
  if (!expandedPromptKey.value && !promptSavingKey.value) return loadPrompts()
})

onMounted(() => {
  void loadPrompts()
})

async function loadPrompts() {
  promptLoading.value = true
  promptError.value = ''
  try {
    promptTemplates.value = await listPromptTemplates()
  } catch (e) {
    promptError.value = errorText(e, '操作失败，请稍后重试')
  } finally {
    promptLoading.value = false
  }
}

function startEditPrompt(template: PromptTemplate) {
  expandedPromptKey.value = template.promptKey
  editingPromptContent.value = template.content
}

function cancelEditPrompt() {
  expandedPromptKey.value = null
  editingPromptContent.value = ''
}

async function savePrompt(template: PromptTemplate) {
  if (promptSavingKey.value) return
  promptSavingKey.value = template.promptKey
  promptError.value = ''
  try {
    await updatePromptContent(template.promptKey, editingPromptContent.value)
    template.content = editingPromptContent.value
    expandedPromptKey.value = null
    editingPromptContent.value = ''
  } catch (e) {
    promptError.value = errorText(e, '操作失败，请稍后重试')
  } finally {
    promptSavingKey.value = ''
  }
}
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>提示词模板</h3>
        <p class="st-pane-desc">
          按场景维护提示词正文，保存后立即对后续生成生效。修改前请确认模板用途，误改会影响全部创作任务。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn" :disabled="promptLoading" @click="loadPrompts">
          <RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ promptLoading ? '加载中…' : '刷新' }}
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="promptError" class="st-alert st-alert--error">
        <strong>提示词加载失败</strong>
        <span>{{ promptError }}</span>
      </div>

      <div v-if="promptTemplates.length === 0 && !promptLoading" class="st-card">
        <div class="st-card-body">
          <div class="st-empty">
            <span class="st-empty-icon">
              <FileCode2 :size="18" :stroke-width="1.7" aria-hidden="true" />
            </span>
            <strong>没有读取到提示词模板</strong>
            <p>请刷新，或确认后端已初始化提示词表。</p>
          </div>
        </div>
      </div>

      <article v-for="group in promptGroups" :key="group.scene" class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>{{ group.scene }}</strong>
            <span>{{ group.items.length }} 条模板</span>
          </div>
        </div>

        <div class="st-list">
          <div v-for="tpl in group.items" :key="tpl.promptKey" class="st-prompt">
            <div class="st-row">
              <div class="st-row-main">
                <div class="st-row-name">
                  {{ tpl.promptKey }}
                  <span class="st-badge">{{ tpl.promptType }}</span>
                </div>
                <p v-if="tpl.description" class="st-row-desc">{{ tpl.description }}</p>
              </div>
              <div class="st-row-controls">
                <button
                  v-if="expandedPromptKey !== tpl.promptKey"
                  type="button"
                  class="st-btn st-btn--sm"
                  @click="startEditPrompt(tpl)"
                >
                  编辑
                </button>
                <span v-else class="st-badge">编辑中</span>
              </div>
            </div>

            <div v-if="expandedPromptKey === tpl.promptKey" class="st-prompt-editor">
              <textarea
                v-model="editingPromptContent"
                class="st-textarea"
                rows="10"
                spellcheck="false"
                :aria-label="`${tpl.promptKey} 提示词内容`"
              />
              <div class="st-form-foot">
                <p class="st-note">
                  {{ editingPromptContent.length }} 字符 · 保存后立即替换当前模板
                </p>
                <div class="st-form-foot-actions">
                  <button type="button" class="st-btn" @click="cancelEditPrompt">取消</button>
                  <button
                    type="button"
                    class="st-btn st-btn--primary"
                    :disabled="promptSavingKey === tpl.promptKey"
                    @click="savePrompt(tpl)"
                  >
                    {{ promptSavingKey === tpl.promptKey ? '保存中…' : '保存并生效' }}
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </article>
    </div>
  </section>
</template>

<style scoped>
.st-prompt {
  border-top: 1px solid var(--border);
}

.st-prompt:first-child {
  border-top: 0;
}

.st-prompt .st-row {
  border-top: 0;
}

.st-prompt-editor {
  display: grid;
  gap: var(--s3);
  padding: 0 var(--s4) var(--s4);
}

.st-prompt-editor .st-textarea {
  min-height: 180px;
}
</style>

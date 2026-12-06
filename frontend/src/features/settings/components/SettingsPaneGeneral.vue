<script setup lang="ts">
const developerMode = defineModel<boolean>('developerMode', { default: false })

const engineeringItems = [
  '运行期开关与枚举值：直接改后端运行时配置，保存即生效。',
  '只读状态：当前部署的模型、检索、存储等实际取值。',
  '连通性检测：MySQL、Redis、向量库、模型 Bean 的实时探测。',
  '知识库索引：向量库、主题中块、子条目与 hybrid 索引的重建。',
  'API 配置：按供应商维护文本模型与 Embedding 配置。',
  '提示词模板：查看并就地修改所有场景的提示词。',
]
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>通用</h3>
        <p class="st-pane-desc">
          选择设置面板的详细程度。普通模式只保留创作流程里会改到的选项，开发者模式额外开放后端工程配置。
        </p>
      </div>
    </header>

    <div class="st-pane-body">
      <div class="st-options">
        <button
          type="button"
          class="st-option"
          :class="{ 'is-active': !developerMode }"
          :aria-pressed="!developerMode"
          @click="developerMode = false"
        >
          <span class="st-option-head">
            <strong>普通模式</strong>
            <span class="st-radio" aria-hidden="true"></span>
          </span>
          <p>面向日常创作：制作能力开关、模型与密钥、付费估算。界面里不出现工程字段和状态面板。</p>
        </button>

        <button
          type="button"
          class="st-option"
          :class="{ 'is-active': developerMode }"
          :aria-pressed="developerMode"
          @click="developerMode = true"
        >
          <span class="st-option-head">
            <strong>开发者模式</strong>
            <span class="st-radio" aria-hidden="true"></span>
          </span>
          <p>在普通模式基础上开放运行期开关、索引状态、连通性检测、API 配置与提示词模板。</p>
        </button>
      </div>

      <article class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>开发者模式包含</strong>
            <span>关闭后这些分类会从左侧隐藏，已保存的后端配置不受影响。</span>
          </div>
        </div>
        <div class="st-card-body">
          <ul class="st-bullets">
            <li v-for="item in engineeringItems" :key="item">{{ item }}</li>
          </ul>
        </div>
      </article>

      <div class="st-alert st-alert--info">
        <strong>{{ developerMode ? '当前：开发者模式' : '当前：普通模式' }}</strong>
        <span>
          创作页会同步这个选择：开启时显示模型连接、生成消耗、评测样例和处理记录，关闭时默认隐藏这些工程信息。
        </span>
      </div>
    </div>
  </section>
</template>

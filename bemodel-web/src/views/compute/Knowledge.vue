<template>
  <div class="page">
    <el-alert title="算力知识" :description="catalog.applicability || '规则说明、恢复手册与故障处理，附出处和适用版本。'" :closable="false" />
    <div class="search-bar">
      <el-input v-model="query" clearable maxlength="200" placeholder="搜索 R-15、恢复手册、回执未知等" @keyup.enter="load" @clear="load" />
      <el-select v-model="category" @change="load"><el-option label="全部分类" value="" /><el-option v-for="(name, key) in categories" :key="key" :label="name" :value="key" /></el-select>
      <el-button type="primary" :loading="busy" @click="load">检索</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div class="catalog-meta">共 {{ catalog.articles?.length || 0 }} 篇 · {{ catalog.version || '-' }} · 维护人：算力平台维护人</div>
    <div v-loading="busy" class="knowledge-layout">
      <nav class="article-list" aria-label="算力知识目录">
        <button v-for="article in catalog.articles" :key="article.id" :class="{ selected: selected?.id === article.id }" @click="selected = article">
          <strong>{{ article.title }}</strong><span>{{ categories[article.category] }} · {{ article.documentVersion }}</span>
        </button>
        <el-empty v-if="!catalog.articles?.length && !busy" description="未找到匹配文档" />
      </nav>
      <el-card v-if="selected" class="article" shadow="never">
        <h2>{{ selected.title }}</h2>
        <div class="article-meta"><el-tag>{{ categories[selected.category] }}</el-tag><span>文档 {{ selected.documentVersion }} · 适用 {{ selected.policyVersion }} · 更新 {{ selected.updatedAt }}</span></div>
        <section v-for="section in selected.sections" :key="section.title"><h3>{{ section.title }}</h3><p>{{ section.text }}</p></section>
        <div class="sources"><h3>出处</h3><p v-for="source in selected.sources" :key="source.locator">{{ source.title }} · {{ source.version }}<br /><span>{{ source.locator }}</span></p></div>
      </el-card>
    </div>
    <p class="boundary">本目录仅收录说明文档。实时事实请到资源、流程与追溯页面核对；账号日志、个人明细、启动命令及原始回执不进入通用知识库。</p>
  </div>
</template>
<script setup>
import { ref, onMounted } from 'vue'
import request from '../../api/request'
const categories = { RULE: '规则说明', RECOVERY: '恢复手册', TROUBLESHOOTING: '故障处理', BOUNDARY: '知识边界' }
const query = ref(''), category = ref(''), busy = ref(false), error = ref(''), catalog = ref({}), selected = ref(null)
async function load () {
  busy.value = true; error.value = ''; selected.value = null; catalog.value = {}
  try {
    catalog.value = await request.get('/compute/knowledge', { params: { q: query.value, category: category.value } })
    selected.value = catalog.value.articles[0] || null
  } catch (e) { error.value = e.message || '知识加载失败' } finally { busy.value = false }
}
onMounted(load)
</script>
<style scoped>
.search-bar { display: flex; gap: 12px; margin: 18px 0 12px; }
.search-bar .el-input { max-width: 480px; }.search-bar .el-select { width: 160px; }
.catalog-meta, .article-meta, .boundary { color: var(--el-text-color-secondary); font-size: 13px; }
.catalog-meta { margin-bottom: 12px; }.knowledge-layout { display: grid; grid-template-columns: 260px minmax(0, 1fr); gap: 20px; align-items: start; }
.article-list { display: flex; flex-direction: column; gap: 6px; max-height: 620px; overflow-y: auto; }
.article-list button { text-align: left; padding: 12px; border: 1px solid var(--el-border-color-light); border-radius: 6px; background: var(--el-bg-color); cursor: pointer; color: var(--el-text-color-primary); }
.article-list button.selected { border-color: var(--el-color-primary); background: var(--el-color-primary-light-9); }
.article-list span { display: block; margin-top: 5px; font-size: 12px; color: var(--el-text-color-secondary); }
h2 { margin: 0 0 12px; font-size: 22px; }h3 { font-size: 16px; margin: 22px 0 8px; }.article-meta { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
p { line-height: 1.8; white-space: pre-wrap; overflow-wrap: anywhere; }.sources { border-top: 1px solid var(--el-border-color-light); margin-top: 24px; }.sources span { color: var(--el-text-color-secondary); font-size: 12px; }.boundary { margin-top: 20px; }
@media (max-width: 900px) { .knowledge-layout { grid-template-columns: 1fr; }.article-list { max-height: 220px; }.search-bar { flex-wrap: wrap; } }
</style>

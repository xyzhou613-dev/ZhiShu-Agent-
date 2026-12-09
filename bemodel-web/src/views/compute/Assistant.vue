<template>
  <div class="page">
    <el-alert title="算力助手" description="只依据后端返回的卡组、申请、流程、证据和告警作答，不代替审批，也不宣布资源已批准或已启动。停止和取消必须二次确认。" :closable="false" />
    <div class="examples">
      <span>可以这样问：</span>
      <el-tag v-for="example in examples" :key="example" class="chip" @click="ask(example)">{{ example }}</el-tag>
    </div>
    <el-input v-model="question" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="例如：申请 3 的状态、流程 2 的进度、当前有哪些治理问题" @keydown.ctrl.enter="ask()" />
    <div class="toolbar">
      <el-button type="primary" :loading="busy" @click="ask()">提问</el-button>
      <el-button @click="question=''; result=null; error=''">清空</el-button>
      <span class="hint">Ctrl + Enter 发送</span>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-card v-if="result" class="answer" shadow="never">
      <div class="head">
        <el-tag :type="result.intent === 'DENIED' ? 'warning' : result.intent === 'UNKNOWN' ? 'info' : 'success'">{{ label(result.intent) }}</el-tag>
        <span class="mode">路由：{{ result.llm === 'LLM' ? '模型辅助' : result.llm === 'RULE' ? '规则' : '规则降级' }}</span>
      </div>
      <p class="text">{{ result.answer }}</p>
      <div v-if="result.citations?.length" class="citations">
        <span>依据：</span>
        <el-tag v-for="cite in result.citations" :key="cite.kind + cite.id" type="info" size="small">{{ cite.kind }} #{{ cite.id }}{{ cite.documentVersion ? ' · 文档 ' + cite.documentVersion + ' · ' + cite.policyVersion : '' }}</el-tag>
      </div>
      <div v-if="result.needsConfirmation" class="confirm">
        <el-alert :title="`这是写操作：${label(result.action.intent)} #${result.action.id}`" type="warning" :closable="false" description="确认后才会调用后端停止或取消接口；未确认不会改变任何调度事实。" />
        <el-button type="danger" :loading="busy" @click="confirmAction">确认执行</el-button>
      </div>
      <el-collapse v-if="result.facts">
        <el-collapse-item title="后端事实（结构化）" name="facts"><pre>{{ pretty(result.facts) }}</pre></el-collapse-item>
      </el-collapse>
    </el-card>
    <el-alert v-if="actionState" :title="actionState" type="success" :closable="false" />
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../api/request'

const examples = ['卡组状态', '申请 1 的状态', '流程 1 的进度', '队列', '告警', '治理问题', '追溯申请 1', 'R-15 规则说明', '恢复手册', '故障处理']
const labels = { GROUPS: '卡组状态', REQUEST: '申请状态', WORKFLOW: '流程进度', JOB: '作业状态', QUEUE: '队列', ALERTS: '流程告警', GOVERNANCE: '数据治理', TRACE: '申请追溯', STOP_WORKFLOW: '停止流程', CANCEL_REQUEST: '取消申请', DENIED: '无权限', UNKNOWN: '需要补充' }
const question = ref(''), result = ref(null), error = ref(''), busy = ref(false), actionState = ref('')
const label = intent => intent === 'KNOWLEDGE' ? '算力知识' : labels[intent] || intent
const pretty = value => JSON.stringify(value, null, 2)

async function ask (preset) {
  const text = (preset || question.value || '').trim()
  if (!text) { error.value = '请先输入问题'; return }
  question.value = text
  busy.value = true; error.value = ''; result.value = null; actionState.value = ''
  try { result.value = await request.post('/compute/assistant/ask', { question: text }) } catch (e) { error.value = e.message || '提问失败，请核对服务端结果' } finally { busy.value = false }
}

async function confirmAction () {
  const action = result.value?.action
  if (!action) return
  busy.value = true; error.value = ''
  try {
    const data = await request.post('/compute/assistant/actions', { intent: action.intent, id: action.id, confirm: true })
    const state = data.state || {}
    actionState.value = `已提交：${label(action.intent)} #${action.id}。当前步骤 ${state.step || '-'}，状态 ${state.status || '-'}；是否完成以流程推进和账本为准。`
    ElMessage.success('已提交，请到流程或申请页查看进度')
  } catch (e) { error.value = e.message || '执行失败，请核对后重试' } finally { busy.value = false }
}
</script>

<style scoped>
.examples { margin: 18px 0 10px; display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.chip { cursor: pointer; }
.toolbar { margin: 12px 0 18px; display: flex; align-items: center; gap: 10px; }
.hint { color: var(--el-text-color-secondary); font-size: 12px; }
.answer { margin-top: 10px; }
.head { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.mode { color: var(--el-text-color-secondary); font-size: 12px; }
.text { line-height: 1.8; margin: 0 0 12px; white-space: pre-wrap; }
.citations { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 12px; color: var(--el-text-color-secondary); font-size: 12px; }
.confirm { margin: 12px 0; display: flex; flex-direction: column; gap: 10px; }
pre { margin: 0; white-space: pre-wrap; word-break: break-all; font-size: 12px; }
</style>

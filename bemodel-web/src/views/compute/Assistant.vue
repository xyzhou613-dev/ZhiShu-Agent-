<template>
  <div class="page">
    <el-alert title="算力助手" description="可以规划和提交算力申请，也可以查询进度和资源。提交、停止和取消都需要确认。" :closable="false" />
    <div class="examples">
      <span>可以这样问：</span>
      <el-tag v-for="example in examples" :key="example" class="chip" @click="ask(example)">{{ example }}</el-tag>
    </div>
    <el-input v-model="question" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="例如：我要两张卡跑训练，或查询申请 3 的状态" @keydown.ctrl.enter="ask()" />
    <div class="toolbar">
      <el-button type="primary" :loading="busy" @click="ask()">提问</el-button>
      <el-button @click="clear">清空</el-button>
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
      <template v-if="result.intent === 'REQUEST_DRAFT'">
        <el-form :model="draft" label-position="top" class="draft-form" @submit.prevent="preview">
          <el-form-item v-for="field in fields" :key="field.key" :label="field.label" :required="field.key !== 'gpuInterconnect'">
            <el-input v-model="draft[field.key]" :placeholder="field.placeholder" :maxlength="512" :disabled="busy || !!submitted" />
          </el-form-item>
          <div v-if="!submitted" class="draft-actions">
            <el-input v-model="followup" maxlength="500" placeholder="用一句话补充，例如员工 1、项目 1、内存 32 GiB" :disabled="busy" @keydown.enter.prevent="addDetails" />
            <el-button :disabled="busy || !followup.trim()" @click="addDetails">补充说明</el-button>
            <el-button type="primary" native-type="submit" :loading="busy">预览申请</el-button>
          </div>
        </el-form>
        <div v-if="currentPreview" class="confirm">
          <el-descriptions :column="2" border>
            <el-descriptions-item label="申请员工">{{ result.references.employeeCode }} · #{{ result.draft.employeeId }}</el-descriptions-item>
            <el-descriptions-item label="项目">{{ result.references.projectName }} · #{{ result.draft.projectId }}</el-descriptions-item>
            <el-descriptions-item label="任务类型">{{ result.references.taskTypeName }} · #{{ result.draft.taskTypeId }}</el-descriptions-item>
            <el-descriptions-item label="GPU 卡数">{{ result.draft.requestedGpuCount }}</el-descriptions-item>
            <el-descriptions-item label="节点内存（字节）">{{ result.draft.memoryBytes }}</el-descriptions-item>
            <el-descriptions-item label="单卡显存（字节）">{{ result.draft.vramBytesPerGpu }}</el-descriptions-item>
            <el-descriptions-item label="镜像">{{ result.draft.imageRef }}</el-descriptions-item>
            <el-descriptions-item label="GPU 互联">{{ result.draft.gpuInterconnect || '未指定' }}</el-descriptions-item>
            <el-descriptions-item label="预估目标卡组">{{ result.estimate.targetGroupCode || '待定' }}</el-descriptions-item>
            <el-descriptions-item label="资源预估">{{ estimateLabel(result.estimate) }}</el-descriptions-item>
            <el-descriptions-item v-if="result.estimate.reasons.length" label="等待或核验原因">{{ result.estimate.reasons.join('、') }}</el-descriptions-item>
            <el-descriptions-item label="预估时间（UTC）">{{ result.estimate.asOf }}</el-descriptions-item>
          </el-descriptions>
          <el-button v-if="!submitted" type="primary" :loading="busy" @click="confirmAction">确认提交申请</el-button>
        </div>
        <el-alert v-else-if="result.needsConfirmation" title="申请内容已修改，请重新预览后确认" type="info" :closable="false" />
      </template>
      <div v-else-if="result.needsConfirmation" class="confirm">
        <el-alert :title="`这是写操作：${label(result.action.intent)} #${result.action.id}`" type="warning" :closable="false" description="确认后才会调用后端停止或取消接口；未确认不会改变任何调度事实。" />
        <el-button type="danger" :loading="busy" @click="confirmAction">确认执行</el-button>
      </div>
      <el-collapse v-if="result.facts">
        <el-collapse-item title="后端事实（结构化）" name="facts"><pre>{{ pretty(result.facts) }}</pre></el-collapse-item>
      </el-collapse>
    </el-card>
    <div v-if="submitted" class="toolbar">
      <el-alert :title="`申请 #${submitted.requestId} 已登记，当前状态 ${submitted.status}`" type="success" :closable="false" />
      <el-button @click="ask(`申请 ${submitted.requestId} 的状态`)">查看申请状态</el-button>
    </div>
    <el-alert v-if="actionState" :title="actionState" type="success" :closable="false" />
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../api/request'

const examples = ['我要两张卡跑训练', '卡组状态', '申请 1 的状态', '流程 1 的进度', '队列', '告警', '治理问题', '追溯申请 1', 'R-15 规则说明', '恢复手册', '故障处理']
const labels = { REQUEST_DRAFT: '申请规划', GROUPS: '卡组状态', REQUEST: '申请状态', WORKFLOW: '流程进度', JOB: '作业状态', QUEUE: '队列', ALERTS: '流程告警', GOVERNANCE: '数据治理', TRACE: '申请追溯', STOP_WORKFLOW: '停止流程', CANCEL_REQUEST: '取消申请', DENIED: '无权限', UNKNOWN: '需要补充' }
const question = ref(''), result = ref(null), error = ref(''), busy = ref(false), actionState = ref('')
const draft = ref({}), followup = ref(''), submitted = ref(null)
const fields = [
  {key: 'employeeId', label: '员工编号'},
  {key: 'projectId', label: '项目编号'},
  {key: 'taskTypeId', label: '任务类型编号'},
  {key: 'requestedGpuCount', label: 'GPU 卡数'},
  {key: 'memoryBytes', label: '节点内存', placeholder: '例如 32 GiB 或字节数'},
  {key: 'vramBytesPerGpu', label: '单卡显存', placeholder: '例如 16 GiB 或字节数'},
  {key: 'imageRef', label: '镜像', placeholder: '例如 registry/train:tag'},
  {key: 'gpuInterconnect', label: 'GPU 互联（选填）', placeholder: '无需互联可填 NONE'}
]
const currentPreview = computed(() => result.value?.intent === 'REQUEST_DRAFT' && result.value.needsConfirmation &&
  JSON.stringify(draft.value) === JSON.stringify(result.value.draft))
function estimateLabel(estimate) {
  if (estimate.selectionStatus === 'UNAVAILABLE') return '暂无法预估'
  const capacity = estimate.feasibility === 'FEASIBLE' ? '容量检查通过'
    : estimate.feasibility === 'INFEASIBLE' ? '容量检查未通过' : '容量待核验'
  if (estimate.selectionStatus === 'PREEMPTION_CHECK_REQUIRED') return capacity + '，需核验抢占与恢复条件'
  if (estimate.selectionStatus === 'WAITING') return capacity + '，预估需要等待'
  return capacity
}
const label = intent => intent === 'KNOWLEDGE' ? '算力知识' : labels[intent] || intent
const pretty = value => JSON.stringify(value, null, 2)

function clear() {
  if (busy.value) return
  question.value = ''; followup.value = ''; draft.value = {}; result.value = null; error.value = ''
  submitted.value = null; actionState.value = ''
}

async function loadReply(path, body) {
  if (busy.value) return false
  busy.value = true; error.value = ''
  try {
    const reply = await request.post(path, body)
    result.value = reply
    draft.value = {...reply.draft}
    return true
  } catch (e) {
    error.value = e.message || '请核对服务端结果'
    return false
  } finally {
    busy.value = false
  }
}

async function ask(preset) {
  if (busy.value) return
  const text = (preset || question.value || '').trim()
  if (!text) { error.value = '请先输入问题'; return }
  clear()
  question.value = text
  await loadReply('/compute/assistant/ask', {question: text})
}
const preview = () => loadReply('/compute/assistant/plan', {draft: draft.value})
async function addDetails() {
  const text = followup.value.trim()
  if (text && await loadReply('/compute/assistant/ask', {question: text, draft: draft.value})) followup.value = ''
}

async function confirmAction () {
  const action = result.value?.action
  if (busy.value || !action || (action.intent === 'SUBMIT_REQUEST' && (!currentPreview.value || submitted.value))) return
  busy.value = true; error.value = ''
  try {
    const data = await request.post('/compute/assistant/actions', {...action, confirm: true})
    if (action.intent === 'SUBMIT_REQUEST') {
      submitted.value = data.state
      return
    }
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
.draft-form { display: grid; grid-template-columns: repeat(auto-fit, minmax(190px, 1fr)); gap: 0 12px; }
.draft-actions { display: flex; flex-wrap: wrap; gap: 8px; grid-column: 1 / -1; }
.draft-actions .el-input { flex: 1 1 280px; }
.confirm { margin: 12px 0; display: flex; flex-direction: column; gap: 10px; }
pre { margin: 0; white-space: pre-wrap; word-break: break-all; font-size: 12px; }
</style>

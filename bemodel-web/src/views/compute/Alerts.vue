<template>
  <div class="page" v-loading="busy">
    <el-alert title="算力流程告警" description="已读只表示维护人员看过告警，不表示通知投递成功、动作成功或恢复完成。解除以最新流程与动作核对结果为准。" :closable="false" />
    <div class="toolbar"><el-button type="primary" @click="refresh">核对流程与告警</el-button><el-button @click="run(load)">刷新列表</el-button></div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table :data="rows">
      <el-table-column prop="id" label="告警" width="75" />
      <el-table-column label="原因" min-width="250"><template #default="{row}">
        <div>{{ row.reason_code }}</div>
        <div>{{ row.action_id ? row.action_error_code : row.last_error }}</div>
      </template></el-table-column>
      <el-table-column prop="request_id" label="申请" /><el-table-column prop="workflow_id" label="流程" /><el-table-column prop="group_code" label="卡组" /><el-table-column prop="action_id" label="动作" />
      <el-table-column label="卡住的步骤" min-width="165"><template #default="{row}">{{ row.action_step || row.step }}</template></el-table-column>
      <el-table-column label="处置状态" min-width="175"><template #default="{row}">
        <div>{{ disposition(row) }} / {{ row.acknowledged_at ? '已读' : '未读' }}</div>
        <div v-if="row.allowed_operation==='WAIT_REEVALUATION'">下次检查（UTC）{{ row.next_run_at || '待调度' }}</div>
      </template></el-table-column>
      <el-table-column label="操作" min-width="200"><template #default="{row}"><el-button v-if="!row.acknowledged_at" link @click="read(row)">标记已读</el-button><el-button link type="primary" @click="$router.push(workbench(row))">{{ row.action_id ? '查看动作' : '查看流程' }}</el-button><el-button link @click="$router.push({path:'/compute/trace',query:{requestId:row.request_id}})">追溯申请</el-button></template></el-table-column>
    </el-table>
    <el-pagination :current-page="page" :total="total" :page-size="20" layout="prev, pager, next" @current-change="changePage" />
  </div>
</template>
<script setup>
import { ref, onMounted } from 'vue'
import request from '../../api/request'
const rows=ref([]),page=ref(1),total=ref(0),busy=ref(false),error=ref('')
async function load(){const data=await request.get('/compute/alerts',{params:{pageNum:page.value}});rows.value=data.list;total.value=data.total}
async function run(fn){busy.value=true;error.value='';try{await fn()}catch(e){error.value=e.message||'操作失败'}finally{busy.value=false}}
const workbench = row => ({
  path: '/compute',
  query: {workflowId: row.workflow_id, ...(row.action_id ? {actionId: row.action_id} : {})}
})
function disposition(row) {
  if (!row.active) return '已解除'
  if (row.allowed_operation === 'WAIT_REEVALUATION') return '等待资源自动重评'
  if (row.allowed_operation === 'RECONCILE') return '回执未知，按原编号核对'
  if (row.allowed_operation === 'RETRY') return '已确认失败，管理员可重试'
  return row.requires_human ? '需人工核验，无法重试' : '待同步流程结果'
}
const refresh=()=>run(async()=>{await request.post('/compute/alerts/refresh');await load()})
const read=row=>run(async()=>{await request.post(`/compute/alerts/${row.id}/read`);await load()})
const changePage=p=>{page.value=p;run(load)}
onMounted(()=>run(load))
</script>
<style scoped>.toolbar{margin:18px 0;}</style>

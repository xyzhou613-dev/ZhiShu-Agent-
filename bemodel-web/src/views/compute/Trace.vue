<template>
  <div class="page" v-loading="busy">
    <el-alert title="按申请追溯当时的依据与执行结果" description="快照为决策当时的封存数据；当前账本查询不等于历史回放。动作摘要不包含启动命令、通知对象或原始回执。" :closable="false" />
    <el-form inline class="toolbar" @submit.prevent="load"><el-form-item label="申请编号"><el-input-number v-model="id" :min="1" :precision="0" /></el-form-item><el-button type="primary" @click="load">查询完整链路</el-button></el-form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <template v-if="data">
      <el-descriptions :column="3" border><el-descriptions-item label="申请">#{{data.request.id}}</el-descriptions-item><el-descriptions-item label="申请员工 / 项目">{{data.request.employee_id}} / {{data.request.project_id}}</el-descriptions-item><el-descriptions-item label="卡数 / 状态">{{data.request.requested_gpu_count}} / {{data.request.status}}</el-descriptions-item></el-descriptions>
      <el-card v-for="recovery in data.recoveries || []" :key="recovery.workflow_id" class="recovery-card">
        <template #header>流程 #{{ recovery.workflow_id }} · 原模型恢复</template>
        <RecoveryProgress :recovery="recovery" />
      </el-card>
      <el-collapse>
        <el-collapse-item v-for="section in sections" :key="section.key" :title="`${section.title}（${data[section.key]?.length || 0}）`" :name="section.key">
          <el-table :data="data[section.key] || []" max-height="460"><el-table-column v-for="column in section.columns" :key="column" :prop="column" :label="column" min-width="140" show-overflow-tooltip /></el-table>
        </el-collapse-item>
      </el-collapse>
    </template>
  </div>
</template>
<script setup>
import { ref, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import request from '../../api/request'
import RecoveryProgress from './RecoveryProgress.vue'
const route=useRoute(),id=ref(Number(route.query.requestId)||undefined),data=ref(null),busy=ref(false),error=ref('')
const sections=[
 {key:'jobs',title:'作业历史',columns:['id','status','effective_gpu_count','started_at','ended_at']},
 {key:'runtimeBindings',title:'容器实例与重建归属历史',columns:['id','instance_id','instance_key','node_key','source_kind','job_id','project_id','replaces_binding_id','bound_at','ended_at']},
 {key:'decisions',title:'正式决策及版本',columns:['id','kind','outcome','reason_code','as_of','rule_set_id','snapshot_id','supersedes_decision_id','current']},
 {key:'checks',title:'逐条规则结果',columns:['id','decision_id','rule_code','version','rule_version_id','definition_version','evaluator_version','result','reason_code']},
 {key:'evidenceLinks',title:'规则与证据关联',columns:['rule_check_id','evidence_id']},
 {key:'snapshots',title:'封存时点与来源策略',columns:['id','as_of','rule_set_id','manifest']},
 {key:'evidence',title:'当时 GPU、节点与队列事实',columns:['id','snapshot_id','source','source_record_ref','observed_at','valid_until','values_json']},
 {key:'workflows',title:'流程及恢复责任',columns:['id','job_id','group_id','step','status','original_deployment_id','restore_revision_id','recovery_state','last_closure_decision_id','end_reason']},
 {key:'actions',title:'操作、失败与重试',columns:['id','workflow_run_id','decision_id','action_type','status','attempt_count','reconcile_count','error_code']},
 {key:'manualRetries',title:'人工重试记录',columns:['workflow_id','action_id','operation_key','attempt_count','actor','reason','started_at','result','error_code','result_at']},
 {key:'events',title:'事件历史',columns:['id','event_type','subject_kind','subject_id','causing_decision_id','action_id','occurred_at']},
 {key:'allocations',title:'预留及分配',columns:['id','job_id','group_id','status','activated_at','closed_at','close_reason']},
 {key:'holds',title:'持有区间与恢复版本',columns:['id','group_id','allocation_id','deployment_id','deployment_revision_id','started_at','ended_at']}
]
async function load(){if(!id.value)return;busy.value=true;error.value='';data.value=null;try{data.value=await request.get(`/compute/trace/requests/${id.value}`)}catch(e){error.value=e.message||'查询失败'}finally{busy.value=false}}
onMounted(()=>{if(id.value)load()})
</script>
<style scoped>.toolbar { margin-top:20px; } .el-collapse, .recovery-card { margin-top:18px; }</style>

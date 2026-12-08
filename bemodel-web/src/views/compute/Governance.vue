<template>
  <div class="page" v-loading="busy">
    <el-alert title="算力数据治理" description="检查来源、字段、时效、数值和恢复配置。重复问题更新原记录；只有重新采集的事实合格后才允许核实关闭。关闭问题不会直接释放资源。" :closable="false" />
    <el-form inline class="toolbar" @submit.prevent="scan">
      <el-form-item label="节点"><el-input v-model="nodeKey" /></el-form-item>
      <el-form-item label="关联申请"><el-input-number v-model="requestId" :min="1" :precision="0" /></el-form-item>
      <el-button type="primary" @click="scan">检查最新数据</el-button><el-button @click="load">刷新列表</el-button>
    </el-form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table :data="rows">
      <el-table-column prop="id" label="问题" width="75" /><el-table-column prop="subject_key" label="对象" />
      <el-table-column prop="reason_code" label="原因" min-width="230" /><el-table-column prop="owner" label="负责人" />
      <el-table-column prop="source" label="登记来源" min-width="180" /><el-table-column prop="occurrences" label="出现次数" width="100" />
      <el-table-column prop="snapshot_id" label="最新快照" /><el-table-column prop="status" label="状态" />
      <el-table-column label="核实"><template #default="{ row }"><el-button v-if="row.status === 'OPEN'" link type="primary" @click="verify(row)">重新检查并核实</el-button><span v-else>{{ row.verified_by }}</span></template></el-table-column>
    </el-table>
    <el-pagination :current-page="page" :total="total" :page-size="20" layout="prev, pager, next" @current-change="changePage" />
  </div>
</template>
<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import request from '../../api/request'
import { useRuntimeStore } from '../../store/runtime'
const nodeKey=ref(useRuntimeStore().info?.nodeKey || 'a800-demo'),requestId=ref(),rows=ref([]),total=ref(0),page=ref(1),busy=ref(false),error=ref('')
async function load(){const data=await request.get('/compute/governance/issues',{params:{pageNum:page.value}});rows.value=data.list;total.value=data.total}
async function run(fn){busy.value=true;error.value='';try{await fn();await load()}catch(e){error.value=e.message || '操作失败，请核对服务端结果'}finally{busy.value=false}}
const scan=()=>run(async()=>{if(!requestId.value)throw new Error('请填写用于固定规则与现场的申请编号');const data=await request.post('/compute/governance/scan',{nodeKey:nodeKey.value,requestId:requestId.value});ElMessage.info(`本次发现 ${data.issuesFound} 项问题，快照 #${data.snapshotId}`)})
const verify=row=>run(async()=>{const data=await request.post(`/compute/governance/issues/${row.id}/verify`);ElMessage[data.resolved?'success':'warning'](data.resolved?'最新事实合格，已核实关闭':data.reason)})
const changePage=p=>{page.value=p;run(load)}
onMounted(()=>run(load))
</script>
<style scoped>.toolbar { margin-top: 20px; }</style>

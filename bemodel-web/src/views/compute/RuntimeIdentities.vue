<template>
  <div class="page">
    <el-alert title="容器归属与历史" description="采集事实与人工核实的业务归属分别记录。未确认归属不会按容器名称猜测；这里的登记与关联不改变申请、分配、持有或执行状态。GPU 列表表示容器请求可见的设备，不代表实时使用。" :closable="false" />
    <el-form inline class="toolbar" @submit.prevent="load">
      <el-form-item label="节点标识"><el-input v-model="node" clearable /></el-form-item>
      <el-form-item label="名称前缀"><el-input v-model="prefix" clearable maxlength="128" /></el-form-item>
      <el-button :loading="busy" type="primary" @click="load">查询实例</el-button>
    </el-form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-table :data="rows" v-loading="busy" @row-click="open" highlight-current-row>
      <el-table-column prop="id" label="实例编号" width="90" /><el-table-column prop="instance_name" label="容器名称" min-width="180" show-overflow-tooltip />
      <el-table-column prop="node_key" label="节点标识" min-width="140" show-overflow-tooltip /><el-table-column prop="runtime_kind" label="运行时" width="100" />
      <el-table-column prop="source_kind" label="来源阶段" width="120" /><el-table-column prop="runtime_state" label="最近观测" width="130" />
      <el-table-column label="归属" width="120"><template #default="{row}"><el-tag :type="row.binding_id ? 'success' : 'warning'">{{row.binding_id ? '已核实关联' : '未确认归属'}}</el-tag></template></el-table-column>
      <el-table-column prop="job_id" label="作业" width="80" /><el-table-column prop="deployment_revision_id" label="部署修订" width="100" />
    </el-table>
    <el-pagination class="pager" layout="total,prev,pager,next" :total="total" :page-size="20" v-model:current-page="page" @current-change="load" />
    <template v-if="detail">
      <h3>实例 #{{detail.id}} · {{detail.instance_key}}</h3>
      <el-alert title="关联只说明已核实的归属，运行与退出以最新观测和正式流程为准" type="info" :closable="false" />
      <h4>观测历史（保留原编号、来源和时间）</h4>
      <el-table :data="detail.observations" max-height="300"><el-table-column v-for="c in ['id','report_id','instance_name','runtime_state','source','source_kind','observed_at','gpu_uuids','gpu_identity_complete']" :key="c" :prop="c" :label="c" min-width="140" show-overflow-tooltip /></el-table>
      <h4>归属及重建接续历史</h4>
      <el-table :data="detail.bindings" max-height="300"><el-table-column v-for="c in ['id','observation_id','job_id','deployment_revision_id','project_id','owner_employee_id','replaces_binding_id','bound_at','ended_at','reason']" :key="c" :prop="c" :label="c" min-width="140" show-overflow-tooltip />
        <el-table-column v-if="canWrite" label="操作" width="130"><template #default="{row}"><el-button v-if="!row.ended_at" link type="warning" :loading="busy" @click="closeBinding(row)">按最新退出观测结束</el-button></template></el-table-column>
      </el-table>
      <el-card v-if="canWrite" class="binding" shadow="never">
        <template #header>核实业务归属</template>
        <p>请核对源容器与已登记业务编号。项目、负责人和物理节点由后端验证；重建接续还需确认旧实例已经退出。</p>
        <el-form label-width="140px">
          <el-form-item label="引用观测编号"><el-input-number v-model="form.observationId" :min="1" :precision="0" /></el-form-item>
          <el-form-item label="作业编号（二选一）"><el-input-number v-model="form.jobId" :min="1" :precision="0" /></el-form-item>
          <el-form-item label="固定部署修订"><el-input-number v-model="form.deploymentRevisionId" :min="1" :precision="0" /></el-form-item>
          <el-form-item label="重建前绑定编号"><el-input-number v-model="form.replacesBindingId" :min="1" :precision="0" /></el-form-item>
          <el-form-item label="核实依据"><el-input v-model="form.reason" type="textarea" maxlength="512" show-word-limit /></el-form-item>
          <el-form-item><el-button type="primary" :loading="busy" @click="bind">登记已核实的归属</el-button></el-form-item>
        </el-form>
      </el-card>
    </template>
  </div>
</template>
<script setup>
import { ref,computed,onMounted } from 'vue'
import request from '../../api/request'
import { useUserStore } from '../../store/user'
import { useRoute } from 'vue-router'
const user=useUserStore(),canWrite=computed(()=>user.user?.role==='ADMIN')
const route=useRoute()
const node=ref(String(route.query.nodeKey||'')),prefix=ref(String(route.query.namePrefix||'')),rows=ref([]),total=ref(0),page=ref(1),detail=ref(null),busy=ref(false),error=ref('')
const form=ref({observationId:undefined,jobId:undefined,deploymentRevisionId:undefined,replacesBindingId:undefined,reason:''})
async function load(){busy.value=true;error.value='';try{const r=await request.get('/compute/runtime-identities',{params:{nodeKey:node.value,namePrefix:prefix.value,pageNum:page.value,pageSize:20}});rows.value=r.list;total.value=r.total}catch(e){error.value=e.message||'查询失败'}finally{busy.value=false}}
async function open(row){busy.value=true;error.value='';try{detail.value=await request.get(`/compute/runtime-identities/${row.id}`);form.value={observationId:detail.value.observations[0]?.id,reason:''}}catch(e){error.value=e.message||'读取历史失败'}finally{busy.value=false}}
async function bind(){if(!form.value.reason?.trim()){error.value='请填写核实依据';return}busy.value=true;error.value='';try{detail.value=await request.post(`/compute/runtime-identities/${detail.value.id}/bindings`,form.value);await load()}catch(e){error.value=e.message||'归属核实未通过'}finally{busy.value=false}}
async function closeBinding(binding){busy.value=true;error.value='';try{detail.value=await request.post(`/compute/runtime-identities/bindings/${binding.id}/close`,{observationId:detail.value.observations[0]?.id});await load()}catch(e){error.value=e.message||'尚不能结束关联'}finally{busy.value=false}}
onMounted(load)
</script>
<style scoped>.toolbar{margin-top:18px}.pager{margin:16px 0}.binding{margin-top:24px}h3{overflow-wrap:anywhere}p{line-height:1.8;color:var(--el-text-color-secondary)}</style>

<template>
  <div class="recovery-progress">
    <el-descriptions :column="2" border>
      <el-descriptions-item label="原部署 / 原卡组">部署 #{{ recovery.original_deployment_id }} / {{ recovery.group_code }}</el-descriptions-item>
      <el-descriptions-item label="固定恢复依据">修订 #{{ recovery.restore_revision_id }}（版本 {{ recovery.restore_revision_version }}） · 需求登记 #{{ recovery.restore_spec_id }}</el-descriptions-item>
      <el-descriptions-item label="当前步骤">{{ steps[recovery.step] || recovery.step }}</el-descriptions-item>
      <el-descriptions-item v-if="recovery.restored_hold_id" label="实际恢复">持有 #{{ recovery.restored_hold_id }} · 修订 #{{ recovery.restored_revision_id }}</el-descriptions-item>
      <el-descriptions-item v-if="recovery.last_error" label="等待或异常">{{ recovery.last_error }}</el-descriptions-item>
      <el-descriptions-item v-if="recovery.next_run_at" label="下次检查（UTC）">{{ recovery.next_run_at }}</el-descriptions-item>
    </el-descriptions>
    <el-table :data="recovery.stages" size="small">
      <el-table-column label="恢复步骤" min-width="140">
        <template #default="{ row }">{{ steps[row.step] || row.step }}</template>
      </el-table-column>
      <el-table-column label="结果" min-width="145">
        <template #default="{ row }">{{ states[row.status] || row.status }}</template>
      </el-table-column>
      <el-table-column label="记录时间（UTC）" prop="occurred_at" min-width="200" />
      <el-table-column label="动作" prop="action_id" width="85" />
      <el-table-column label="原因" prop="error_code" min-width="145" />
    </el-table>
  </div>
</template>

<script setup>
defineProps({ recovery: { type: Object, required: true } })

const steps = {
  NOTIFY: '抢占前通知', DRAIN: '摘流', WAIT_INFLIGHT: '等待在途请求结束', STOP: '原部署停服',
  HANDOVER: '原子交接', CONTINUE_HANDOVER: '接续训练交卡', ABORT_STOPPED: '撤销训练并恢复',
  START_JOB: '启动训练', RUNNING: '训练运行中', STOP_JOB: '停止训练', RELEASE: '回收训练资源',
  RESTORE_CHECK: '重评队首与恢复条件', RESTORE_RESERVATION: '恢复资源预留',
  RESTORE: '启动原模型', HEALTH_CHECK: '健康检查', RESUME_TRAFFIC: '接回流量',
  RESTORED_NOTICE: '恢复通知', ABORT_HEALTH: '撤销后的健康检查', ABORT_RESUME: '撤销后接回流量', DONE: '已结束'
}
const states = {
  PENDING: '尚未确认', RUNNING: '处理中', UNKNOWN: '结果未知，等待核对', SUCCEEDED: '已确认',
  FAILED: '失败', UNCONFIRMED: '回执尚未确认结果', WAIT_RESOURCE: '等待资源', NOT_APPLICABLE: '无需执行'
}
</script>

<style scoped>
.recovery-progress { margin: 14px 0; }
</style>

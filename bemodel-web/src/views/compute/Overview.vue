<template>
  <div class="page">
    <el-alert :title="runtime.info?.simulation ? '算力资源总览 · 模拟环境' : '算力资源总览'" type="info" :closable="false" description="观测与资源账本分别展示。是否可以执行，以申请的正式决策和流程回执为准。" />
    <div class="links">
      <el-button type="primary" @click="$router.push('/compute')">申请与流程</el-button>
      <el-button v-if="canManage" @click="$router.push('/compute/governance')">数据治理</el-button>
      <el-button v-if="canManage" @click="$router.push('/compute/trace')">申请追溯</el-button>
      <el-button v-if="canManage" @click="$router.push('/compute/alerts')">算力告警</el-button>
    </div>
    <ComputeResourceOverview />
  </div>
</template>
<script setup>
import { computed } from 'vue'
import { useRuntimeStore } from '../../store/runtime'
import { useUserStore } from '../../store/user'
import ComputeResourceOverview from '../datasource/ComputeResourceOverview.vue'
const runtime = useRuntimeStore(), user = useUserStore()
const canManage = computed(() => ['ADMIN', 'EDITOR'].includes(user.user?.role))
</script>
<style scoped>.links { margin: 18px 0; }</style>

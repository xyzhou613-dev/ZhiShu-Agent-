import { defineStore } from 'pinia'
import { useUserStore } from './user'

export const useRuntimeStore = defineStore('runtime', {
  state: () => ({ info: null, token: null, pending: null }),
  getters: { computeMode: s => !!s.info },
  actions: {
    async load() {
      const token = useUserStore().token
      if (this.token === token) return this.pending || this.info
      this.token = token
      this.info = null
      const pending = (async () => {
        try {
          const response = await fetch('/api/compute/runtime', { headers: { Authorization: `Bearer ${token}` } })
          const body = response.ok ? await response.json() : null
          if (this.token === token) this.info = body?.code === 0 ? body.data : null
        } catch { this.token = null }
        return this.info
      })()
      this.pending = pending
      try { return await pending } finally { if (this.pending === pending) this.pending = null }
    }
  }
})

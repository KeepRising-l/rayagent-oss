<script setup>
import RayButton from '@/components/ui/RayButton.vue'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
</script>

<template>
  <div class="nf">
    <div class="nf-card glass-strong">
      <span class="code">404</span>
      <h1 class="title">这个页面走丢了</h1>
      <p class="desc">地址可能拼错，或者该功能还没上线。</p>
      <div class="actions">
        <RayButton variant="primary" @click="$router.replace(auth.isLoggedIn ? '/chat' : '/login')">
          {{ auth.isLoggedIn ? '回到对话' : '去登录' }}
        </RayButton>
        <RayButton variant="ghost" @click="$router.back()">返回上一页</RayButton>
      </div>
    </div>
  </div>
</template>

<style scoped>
.nf {
  position: relative;
  z-index: var(--z-app);
  min-height: 100vh;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: calc(24px + var(--safe-top)) calc(24px + var(--safe-right))
    calc(24px + var(--safe-bottom)) calc(24px + var(--safe-left));
}

.nf-card {
  max-width: 420px;
  width: 100%;
  padding: 32px;
  border-radius: var(--radius-xl);
  box-shadow: var(--shadow-lv3);
  text-align: center;
}

.code {
  font-family: var(--mono);
  font-size: 40px;
  font-weight: 700;
  color: var(--accent);
  letter-spacing: 0.06em;
}

.title {
  margin-top: 8px;
  font-size: 18px;
  font-weight: 700;
}

.desc {
  margin-top: 6px;
  font-size: 13px;
  color: var(--text-dim);
}

.actions {
  margin-top: 20px;
  display: flex;
  gap: 10px;
  justify-content: center;
  flex-wrap: wrap;
}
</style>

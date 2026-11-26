<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import RayButton from '@/components/ui/RayButton.vue'
import RayIcon from '@/components/ui/RayIcon.vue'
import { useAuthStore } from '@/stores/auth'
import { useNoticeStore } from '@/stores/notice'
import { fmtTime } from '@/utils/format'

const auth = useAuthStore()
const notice = useNoticeStore()
const dialog = ref(null)
const confirming = ref(false)
let timer = null
let checking = false
let disposed = false

async function check() {
  if (checking || disposed || document.visibilityState === 'hidden') return
  checking = true
  try { await notice.checkForAnnouncements() } finally { checking = false }
}

watch(() => auth.user?.userId, (id) => {
  notice.syncUser(id)
  // 切账号时旧请求可能仍在途；新账号独立检查，不受旧请求锁阻塞。
  if (id != null) notice.checkForAnnouncements()
}, { immediate: true })

watch(() => notice.popup?.id, async (id) => {
  if (id == null) dialog.value?.close()
  else if (dialog.value && !dialog.value.open) dialog.value.showModal()
}, { flush: 'post' })

async function confirm() {
  const id = notice.popup?.id
  if (id == null || confirming.value) return
  confirming.value = true
  try {
    // 持久化成功再收起；失败仍可重试，不让公告在用户眼前消失。
    const ok = await notice.markViewed(id)
    if (ok) {
      notice.dismissPopup()
      notice.offerNextPopup()
    }
  } finally { confirming.value = false }
}

function onVisibilityChange() { if (document.visibilityState === 'visible') check() }

onMounted(() => {
  if (notice.popup) dialog.value?.showModal()
  timer = setInterval(check, 60_000)
  window.addEventListener('focus', check)
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  disposed = true
  clearInterval(timer)
  window.removeEventListener('focus', check)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <Teleport to="body">
    <dialog ref="dialog" class="announcement-dialog" aria-labelledby="announcement-title"
      @cancel.prevent="!confirming && notice.dismissPopup()"
      @click="event => { if (event.target === dialog && !confirming) notice.dismissPopup() }">
      <article v-if="notice.popup" class="announcement-card">
        <header>
          <span class="announcement-label"><RayIcon name="bell" :size="17" /> 新公告</span>
          <button type="button" class="close-btn" aria-label="稍后查看公告" :disabled="confirming" @click="notice.dismissPopup()">
            <RayIcon name="close" :size="18" />
          </button>
        </header>
        <h2 id="announcement-title">{{ notice.popup.title }}</h2>
        <time>{{ fmtTime(notice.popup.createdAt) }}</time>
        <div class="announcement-content">{{ notice.popup.content }}</div>
        <footer>
          <RayButton :disabled="confirming" @click="notice.dismissPopup()">稍后查看</RayButton>
          <RayButton variant="primary" :loading="confirming" @click="confirm">我知道了</RayButton>
        </footer>
      </article>
    </dialog>
  </Teleport>
</template>

<style scoped>
.announcement-dialog {
  width: min(480px, calc(100vw - 32px));
  max-height: calc(100dvh - 48px - var(--safe-top) - var(--safe-bottom));
  margin: auto;
  padding: 0;
  overflow: auto;
  border: 1px solid var(--border-2);
  border-radius: var(--radius-lg);
  background: var(--panel-bg);
  color: var(--text);
  box-shadow: 0 16px 64px rgb(0 0 0 / 18%);
}
.announcement-dialog::backdrop { background: rgb(0 0 0 / 35%); }
.announcement-card { padding: 24px; }
header, .announcement-label, footer { display: flex; align-items: center; gap: 10px; }
header { justify-content: space-between; }
.announcement-label { color: var(--text-muted); font-size: 13px; }
.close-btn { display: grid; place-items: center; width: 32px; height: 32px; border-radius: var(--radius-sm); }
.close-btn:hover { background: var(--hover); }
h2 { margin: 16px 0 8px; font-size: 21px; line-height: 1.4; overflow-wrap: anywhere; }
time { color: var(--text-dim); font-size: 12px; }
.announcement-content { margin: 20px 0 24px; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.8; font-size: 14px; }
footer { justify-content: flex-end; flex-wrap: wrap; }
@media (max-width: 480px) { .announcement-card { padding: 20px; } }
</style>

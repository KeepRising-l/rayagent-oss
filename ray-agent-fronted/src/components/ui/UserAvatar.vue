<script setup>
import { computed, watch } from 'vue'
import { useAuthStore } from '@/stores/auth'
import { avatarPreset } from '@/utils/avatars'
const props = defineProps({size:{type:Number,default:36}})
const auth = useAuthStore()
const initial = computed(() => auth.displayName.slice(0,1).toUpperCase())
const preset = computed(() => avatarPreset(auth.user?.avatar))
watch(() => [auth.user?.userId,auth.user?.avatar], () => auth.loadAvatar(), {immediate:true})
</script>
<template>
  <span class="user-avatar" role="img" aria-label="我的头像" :style="{'--user-avatar-size':`${props.size}px`,background:preset?.css}">
    <img v-if="auth.avatarUrl" :src="auth.avatarUrl" alt="" @error="auth.useDefaultAvatar()" />
    <span v-else aria-hidden="true">{{ initial }}</span>
  </span>
</template>
<style scoped>
.user-avatar { display:inline-grid; place-items:center; width:var(--user-avatar-size); height:var(--user-avatar-size); flex:none; overflow:hidden; border-radius:50%; background:var(--accent-soft); color:var(--text); font-size:calc(var(--user-avatar-size) * .42); font-weight:650; line-height:1; }
.user-avatar img { display:block; width:100%; height:100%; object-fit:cover; }
</style>

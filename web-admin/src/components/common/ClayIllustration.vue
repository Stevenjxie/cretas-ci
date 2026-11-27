<script setup lang="ts">
defineProps<{ name: string; width: number; height: number; eager?: boolean }>();
</script>

<template>
  <img
    :src="`/clay/${name}.webp`"
    :srcset="`/clay/${name}@2x.webp 2x`"
    :width="width"
    :height="height"
    :loading="eager ? 'eager' : 'lazy'"
    decoding="async"
    alt=""
  >
</template>

<style scoped>
img { object-fit: contain; flex-shrink: 0; }
</style>

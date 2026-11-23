<script setup lang="ts">
defineProps<{ description?: string; image?: string; imageSize?: number }>();
</script>
<template>
  <UEmpty :description="description" :icon="!image && !$slots.image ? 'i-lucide-inbox' : undefined">
    <template v-if="image || $slots.image || imageSize" #leading>
      <slot name="image">
        <img v-if="image" :src="image" alt="" :width="imageSize" />
        <UIcon v-else name="i-lucide-inbox" class="text-muted" :style="{ width: (imageSize ?? 48) + 'px', height: (imageSize ?? 48) + 'px' }" />
      </slot>
    </template>
    <template v-if="$slots.description" #description><slot name="description" /></template>
    <template v-if="$slots.default" #actions><slot /></template>
  </UEmpty>
</template>

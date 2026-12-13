<script setup lang="ts">
import { computed } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useT } from '@/i18n-pilot/useT';
import { ROLE_LABELS } from '@/utils/enumDisplay';

const { t } = useT();
const route = useRoute();
const router = useRouter();

const message = computed(() => {
  const from = route.query.from;
  const roles = typeof from === 'string' && from.startsWith('/') && !from.startsWith('//')
    ? router.resolve(from).meta.roles
    : undefined;
  // 名单不完整时不能误报允许范围，也不能向用户展示内部码。
  if (!Array.isArray(roles) || !roles.length
    || !roles.every(role => typeof role === 'string' && Object.hasOwn(ROLE_LABELS, role))) {
    return t('errors.forbiddenPage.generic');
  }
  return t('errors.forbiddenPage.roles', { roles: roles.map(role => ROLE_LABELS[role]).join(' / ') });
});

function goBack() {
  router.go(-1);
}

function goHome() {
  router.push('/dashboard');
}
</script>

<template>
  <div class="error-page">
    <div class="error-content">
      <h1 class="error-code">403</h1>
      <h2 class="error-title">{{ t('errors.forbiddenPage.title') }}</h2>
      <p class="error-message">{{ message }}</p>
      <div class="error-actions">
        <el-button @click="goBack">{{ t('errors.forbiddenPage.back') }}</el-button>
        <el-button type="primary" @click="goHome">{{ t('errors.forbiddenPage.home') }}</el-button>
      </div>
    </div>
  </div>
</template>

<style lang="scss" scoped>
.error-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: #f5f7fa;
}

.error-content {
  text-align: center;
  padding: 40px;

  .error-code {
    font-size: 120px;
    font-weight: 700;
    color: var(--cs-primary);
    margin: 0;
    line-height: 1;
  }

  .error-title {
    font-size: 24px;
    color: #333;
    margin: 16px 0;
  }

  .error-message {
    font-size: 14px;
    color: #999;
    margin-bottom: 32px;
  }

  .error-actions {
    display: flex;
    gap: 16px;
    justify-content: center;
  }
}
</style>

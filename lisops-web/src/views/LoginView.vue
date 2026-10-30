<script setup lang="ts">
// 登录页面入口：提交账号密码并展示安全错误，任何提交结果均清除输入密码。
import ValidatedForm from '../components/ValidatedForm.vue';
import { ref } from 'vue';
import { ApiError } from '../api/client';
import OperationFeedback from '../components/OperationFeedback.vue';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';

const username = ref('');
const password = ref('');
const { login } = useSession();
const { pending, failure, execute } = useOperation();

/** 提交登录动作，并在成功或失败后清除内存中的输入密码。 */
function submitLogin(): void {
  void execute(async () => {
    try {
      await login({ username: username.value, password: password.value });
    } finally {
      password.value = '';
    }
  });
}
</script>

<template>
  <main class="login-layout">
    <section class="login-introduction">
      <a class="wordmark" href="#" @click.prevent>Lis<span>Ops</span></a>
      <p class="eyebrow">OPERATIONS WORKSPACE</p>
      <h1>让每一台主机，<br />都有清晰的归属。</h1>
      <p>统一管理资产、用户权限与注册凭证，让运维从可靠的基础开始。</p>
    </section>
    <section class="login-card" aria-labelledby="login-heading">
      <span class="environment-badge">欢迎回来</span>
      <h2 id="login-heading">登录工作台</h2>
      <p class="muted">请使用管理员分配的账户登录。</p>
      <ValidatedForm
        :model="{ username, password }"
        class="form-stack"
        @submit.prevent="submitLogin"
      >
        <el-form-item
          label="用户名"
          prop="username"
          :rules="[
            { required: true, message: '请填写用户名', trigger: 'change' },
            { max: 128, message: '用户名最多128个字符', trigger: 'blur' }
          ]"
          ><el-input
            v-model="username"
            name="username"
            autocomplete="username"
            required
            maxlength="128"
            autofocus
        /></el-form-item>
        <el-form-item
          label="密码"
          prop="password"
          :rules="[
            { required: true, message: '请填写密码', trigger: 'change' },
            { max: 256, message: '密码最多256个字符', trigger: 'blur' }
          ]"
          ><el-input
            v-model="password"
            name="password"
            type="password"
            autocomplete="current-password"
            required
            maxlength="256"
        /></el-form-item>
        <p
          v-if="failure instanceof ApiError && failure.status === 401"
          class="notice danger"
          role="alert"
        >
          登录失败，请检查登录信息或稍后重试。
        </p>
        <OperationFeedback v-else :failure="failure" />
        <el-button type="primary" class="primary" native-type="submit" :disabled="pending">
          {{ pending ? '正在登录…' : '登录' }}
        </el-button>
      </ValidatedForm>
      <p class="fine-print">登录凭据通过受保护的 Cookie 维护。</p>
    </section>
  </main>
</template>

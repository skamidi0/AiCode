<template>
  <h2>Miniapps 本地桥接</h2>
  <p>插件只负责注册本地 OpenAI 供应商、检查状态和托管 <code>miniapps-farm serve</code> 进程；Go 二进制需要先在容器终端中安装或编译。</p>

  <section class="card">
    <h3>供应商地址</h3>
    <p><code>http://127.0.0.1:20129/v1</code></p>
  </section>

  <section class="card">
    <h3>首次登录</h3>
    <p>Turnstile Token 和邮箱 magic-link 仍需在终端完成，插件不能绕过浏览器验证码或邮箱链接。</p>
    <pre>miniapps-farm login --email 你的邮箱 --manual
miniapps-farm serve --addr 127.0.0.1:20129</pre>
  </section>

  <section class="actions">
    <button :disabled="busy" @click="refresh">刷新状态</button>
    <button :disabled="busy" @click="start">启动桥接</button>
    <button :disabled="busy" @click="stop">停止桥接</button>
  </section>

  <pre>{{ output }}</pre>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';

const busy = ref<boolean>(false);
const output = ref<string>('尚未获取状态');

async function invoke(handler: string): Promise<void> {
  if (busy.value) return;
  busy.value = true;
  output.value = '请求中…';
  try {
    const result = await window.aicode.invoke(handler);
    output.value = JSON.stringify(result, null, 2);
  } catch (error) {
    output.value = '操作失败：' + (error instanceof Error ? error.message : String(error));
  } finally {
    busy.value = false;
  }
}

function refresh(): Promise<void> {
  return invoke('bridge.status');
}

function start(): Promise<void> {
  return invoke('bridge.start');
}

function stop(): Promise<void> {
  return invoke('bridge.stop');
}

onMounted(() => {
  void refresh();
});
</script>

<style>
:root {
  color-scheme: light dark;
}

body {
  margin: 0;
  padding: 20px;
  font-family: system-ui, -apple-system, "Segoe UI", sans-serif;
  line-height: 1.6;
  color: var(--aicode-text, #1f2328);
  background: var(--aicode-background, #ffffff);
}

h2 {
  margin: 0 0 8px;
  font-size: 20px;
}

h3 {
  margin: 0 0 8px;
  font-size: 15px;
}

p,
li {
  color: var(--aicode-text-secondary, #59636e);
}

code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.card {
  margin-top: 16px;
  padding: 12px;
  border-radius: 10px;
  background: var(--aicode-surface, #f6f8fa);
}

.actions {
  display: flex;
  gap: 10px;
  margin-top: 16px;
  flex-wrap: wrap;
}

button {
  padding: 10px 16px;
  border: 0;
  border-radius: 10px;
  background: var(--aicode-primary, #0969da);
  color: #ffffff;
  font-size: 15px;
}

button:disabled {
  opacity: 0.55;
}

pre {
  margin-top: 16px;
  padding: 12px;
  border-radius: 10px;
  overflow: auto;
  background: var(--aicode-surface, #f6f8fa);
  font-size: 12px;
  white-space: pre-wrap;
}
</style>

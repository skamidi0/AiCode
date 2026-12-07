# Miniapps Bridge 插件原型

这是 AiCode 宿主的轻量插件原型，用于把外置 `miniapps-farm` Go 桥接程序注册成本地 OpenAI 兼容供应商。

## 范围

- 常驻 JavaScript 插件进程负责状态检查、启动和停止外部 `miniapps-farm` 进程。
- 插件清单注册 `http://127.0.0.1:20129/v1` 本地供应商。
- 不内置 Go 二进制、不复制远程账号会话、不读取或导出 Cookie。
- 登录仍在容器终端完成：Turnstile Token 必须由真实浏览器生成，magic-link 必须通过邮箱链接确认。

## 前置条件

1. 在 AiCode Linux 容器中安装或编译 `miniapps-farm`，确保 `miniapps-farm` 位于 `PATH`。
2. 终端执行登录：

```bash
miniapps-farm login --email 你的邮箱 --manual
```

3. 按工具提示粘贴 Turnstile Token 和邮箱中的登录链接。

## 插件提供的工具

- `bridge.status`：检查托管进程、`/healthz`、`/v1/credits` 和最近日志。
- `bridge.start`：运行 `miniapps-farm serve --addr=127.0.0.1:20129`，并等待健康检查。
- `bridge.stop`：停止本插件托管的桥接进程。

## 限制

- 如果二进制已经由其他终端启动，插件只能检测健康状态，不能接管那个外部进程。
- 工具调用是桥接侧的 JSON 协议转换，不是原生 Function Calling；可靠性取决于所选模型。
- 后续若要内置 ARM64 Linux 二进制，需要单独验证 proot 执行权限、ABI、体积、许可证和会话目录。

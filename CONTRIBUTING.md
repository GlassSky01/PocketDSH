# PocketDSH 开发指南

## 提交规范

提交标题使用 `type(scope): summary`。`type` 用小写英文，`scope` 写主要受影响的模块（如 `android`、`chat`、`workspace`、`history`），涉及全项目时可省略。`summary` 可用中文或英文，简短说明变更。

| 类型 | 用途 | 示例 |
| --- | --- | --- |
| `feat` | 新增功能 | `feat(history): 支持 DSH 会话双向导入导出` |
| `fix` | 修复行为或界面问题 | `fix(chat): 统一聊天顶栏图标线宽` |
| `docs` | 修改文档或待办 | `docs: 更新提交规范和待办` |
| `refactor` | 调整实现结构，保持用户可见行为 | `refactor(workspace): 提取目录绑定逻辑` |
| `test` | 新增或调整测试 | `test(android): 验证锁屏时的文件读取` |
| `chore` | 维护依赖、构建或仓库配置 | `chore(android): 更新 Gradle Wrapper` |

每次提交围绕一个可以独立验证和回退的目标。依赖彼此的 Web 和 Android 改动可以一起提交，独立的功能或修复分开提交。涉及数据迁移、权限或兼容性时，在正文中记录影响和验证结果。

提交前查看暂存区，排除 API 密钥、个人会话备份、本机配置和生成的 APK。按改动范围验证，Web 改动运行 `npm run type` 和 `npm run lint`，Android 改动在 Android 项目目录运行 `.\gradlew.bat assembleDebug lintDebug`，纯文档改动检查链接和 `git diff --check`。

## 委派后端任务

本项目的 [MCP 配置](.codex/config.toml) 将 `deepseek_worker` 接入本地 Codex。需要项目已受信任，且 Codex 能通过 PATH 启动 Git 和 Node.js 22 或更新版本。连接器支持兼容 OpenAI Chat Completions 的 API。远程地址须使用 HTTPS，同一台电脑上的代理可使用 `http://127.0.0.1:端口` 或 `http://[::1]:端口`。

| 环境变量 | 值 |
| --- | --- |
| `POCKETDSH_WORKER_BASE_URL` | 供应商的 API Base URL。可填完整的 `/chat/completions` 地址 |
| `POCKETDSH_WORKER_MODEL` | 供应商指定的模型 ID |
| `POCKETDSH_WORKER_API_KEY` | 供应商的 API Key，保存在本机环境中 |

Windows 桌面版可在系统的「编辑帐户的环境变量」中添加这三个用户变量，完全退出并重新打开 Codex，再打开 PocketDSH 项目。Codex CLI 可从已经设置这些变量的终端启动。用 `check_connection` 测试 API 连接，它只发送一条短提示。

使用 `delegate_backend_task` 时，Codex 提供具体任务、允许修改的路径和可选的只读参考路径。工具从当前提交读取列出的 UTF-8 源码并发送给供应商，将模型生成的编辑应用到临时 Git 工作树。可编辑路径也可以指定要新建的源文件。当前工作区中尚未提交的内容不会被读取或发送。委派任务和连接测试都使用 `reasoning_effort: "low"`。

在用户授权的范围内，Codex 可自行判断何时委派，优先选择接口明确、可以独立验证的小任务。Codex 检查返回的工作树及差异，在验证改动后再把通过的部分整合到项目。第三方模型只提交文件编辑指令，测试由 Codex 在审查源码后执行。

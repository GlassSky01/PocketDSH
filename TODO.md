# PocketDSH 待办

PocketDSH 是在 Android 手机上独立执行任务的 Agent。界面用 Web 技术编写并打包成 APK，手机直连用户配置的模型 API。首版在本地保存会话，工作区使用用户通过系统文件管理器选定的外部目录。第三方 DSH 插件留待后续评估。

## 下一批

- [x] 在 Android 授权后，允许 Agent 直接搜索手机主共享存储并读取找到的文本文件。写入仍限于当前工作区。
- [x] 将主页右上角文件夹图标的线条粗细调整为与右侧「新会话」图标一致。
- [x] 将桌面版 DSH `0.2.2-rc.5` 的主会话日志 ZIP 单向导入 PocketDSH。

## 第一版

- [x] 确定独立运行、直连 API 和锁屏继续执行的范围。
- [x] 接入官方开源 DeepSeek Chat Demo，作为 PocketDSH 的 Web 聊天界面。
- [x] 在 Web 侧栏新建和切换工作区，分组保存会话及恢复上次选中的工作区。
- [x] 打包为 Android 调试 APK，接入 Android 前台服务和应用私有存储。
- [x] 在 Web 设置页配置提供商、API 地址、模型名和 Key，接通 DeepSeek API、OpenAI Chat Completions 和 Anthropic Messages。
- [x] Android API 密钥使用 Keystore 加密，模型元数据与会话保存在应用私有存储。
- [x] 接通流式回复、停止生成、本地历史及现有 Chat Demo ZIP 导入导出。
- [x] 在发送长会话前自动压缩较早问答，复用对应分支的摘要。
- [x] 支持 `/compact` 手动压缩，并在 Android 多步工具执行中裁剪长结果、压缩旧步骤和恢复上下文溢出。
- [x] 在 Android 工作区会话中支持多步文件工具调用，以及受支持的 DeepSeek 模型联网搜索和读取网页。
- [ ] 实现任务清单和向用户提问。
- [x] 从 Android 文件管理器选择和打开工作区，Agent 可列出、读取、搜索和写入工作区文本文件。
- [x] Android 模拟器使用模拟模型验证熄屏后执行多步文件任务、保存已完成步骤和返回结果。
- [ ] 补齐需要用户审批时的暂停、通知和继续，以及进程被终止后的任务恢复。
- [ ] 在 Android 真机上验证锁屏期间的多步工具调用、通知和结果回填。

## 后续

- [ ] 评估 Android 上的终端和脚本运行环境。
- [ ] 增加子 Agent、MCP、Skills、定时任务和工作流。

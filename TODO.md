# PocketDSH 待办

PocketDSH 是在 Android 手机上独立执行任务的 Agent。界面用 Web 技术编写并打包成 APK，手机直连用户配置的模型 API。首版采用本地会话和 App 工作区，第三方 DSH 插件暂不纳入。

## 第一版

- [x] 确定独立运行、直连 API 和锁屏继续执行的范围。
- [x] 接入官方开源 DeepSeek Chat Demo，作为 PocketDSH 的 Web 聊天界面。
- [x] 在 Web 侧栏新建和切换工作区，分组保存会话及恢复上次选中的工作区。
- [ ] 打包为 Android APK，接入 Android 前台服务和应用私有存储。
- [x] 在 Web 设置页配置提供商、API 地址、模型名和 Key，接通 DeepSeek API、OpenAI Chat Completions 和 Anthropic Messages。
- [ ] 将浏览器的模型配置和 Key 存储接入 Android 原生安全存储。
- [ ] 接通流式回复、停止生成、本地历史和上下文压缩。
- [ ] 实现多步工具调用、任务清单、向用户提问、审批和读取网页。
- [ ] 支持附件导入和 App 工作区内的文件读取、搜索、编辑及产物导出。
- [ ] 任务锁屏后继续执行，完成或需要审批时通知。持久化每个已完成步骤，解锁后能查看完整结果。
- [ ] 在 Android 真机上验证锁屏期间的多步工具调用、通知和结果回填。

## 后续

- [ ] 评估 Android 上的终端和脚本运行环境。
- [ ] 增加子 Agent、MCP、Skills、定时任务和工作流。

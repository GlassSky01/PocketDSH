# PocketDSH

PocketDSH 是运行在 Android 手机上的独立 Agent，通过手机直连用户配置的模型 API。Web 聊天界面基于 [DeepSeek Chat Demo](https://github.com/deepseek-ai/chat-demo/tree/cdf9617c5f265d58e0e1805635b2c10a3d41284d)，上游采用 [MIT 许可证](LICENSE)。

## Web 开发

```powershell
pnpm install --frozen-lockfile
npm run dev -- --port 4176 --host 127.0.0.1
npm run build
```

旧原型的本地会话会在同一浏览器、同一站点首次打开时导入，旧附件保留原先记录的文件名。现有历史备份采用 Chat Demo 的 ZIP 格式，导入会在确认并完成校验后替换本地历史。格式说明见[历史导入导出](src/services/chat/history/README.md)。

## 导入 DSH 会话

在桌面版 DSH 的会话菜单选择「下载会话日志」，然后在 PocketDSH 打开「设置 → 通用设置 → 从 DSH 导入」，选择 ZIP、查看预览并选定目标工作区。导入后会显示会话和工作区名称。同一份归档可以多次导入任意工作区，每次导入都会创建独立会话。它支持 DSH `0.2.2-rc.5` 使用的 `session.v4.jsonl` 归档，保留问答、思考、可映射的联网记录和可用图片。普通附件保留文件名，跳过的工具和子会话会在预览中说明。

## 长会话上下文

应用会按当前模型的「上下文窗口」和输出预算估算用量。窗口未填写时按 32,768 token 估算。接近预算时，应用调用当前模型摘要较早的问答，保留原始历史并在后续请求复用同一分支的摘要。会话空闲时也可以在输入框发送 `/compact` 手动压缩。摘要请求会产生额外 API 用量。

Android 启用工作区或共享存储工具时，会在每次模型调用前检查上下文。超预算时先裁剪过长工具结果的中间部分，需要时再摘要较早的完整工具往返。最新一组工具调用与结果一起保留。在供应商明确报告上下文溢出、当前请求尚未输出回复，而且确实缩减了上下文时，应用会重试一次该模型请求。Android 工具步骤的摘要供本次任务继续执行使用。

「设置 → 模型」参考 [DeepSeek Harness 的模型设置源码](https://github.com/deepseek-ai/deepseek-harness/tree/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/client/ui-settings-models)。该项目采用 MIT 许可证。PocketDSH 浏览器版支持 DeepSeek API、OpenAI Chat Completions 和 Anthropic Messages，第三方连接目前只发送文本，模型选项保存在浏览器。

## Android

Android 包将 Web 界面打包进应用，模型请求由手机直接发往配置的 HTTPS API。需要 JDK 17 或更新版本、Android SDK Platform 35 和 Build Tools 35.0.0。

```powershell
pnpm install --frozen-lockfile
$env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android/Sdk'
Set-Location android
.\gradlew.bat assembleDebug lintDebug
```

APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`。安装后在「设置 → 模型」配置密钥，密钥由 Android Keystore 保护。点击侧栏「工作区」旁的新增按钮，在系统文件管理器中选一个文件夹即可创建工作区。「⋯ → 重命名」只改应用内的显示名称。「在文件夹显示」用 Android 文件界面打开工作区目录。删除工作区会解除目录关联，会话、原文件夹及其中的文件都会保留。

首次启动可授权 Documents 或其下的 PocketDSH 文件夹，默认全局目录为 `Documents/PocketDSH/.dsh`。已开启共享存储管理权限时会自动初始化。也可以在「设置 → Agent」更改目录，或直接编辑其中的 `AGENTS.md`。切换目录不迁移文件。旧版独立指令和 `.agents` 不再参与加载。

运行时上下文会告知模型全局目录的位置和权限。无工作区时也能使用 `~/.dsh/` 路径，读写使用已授予的权限。工作区和全局目录都支持删除子目录，非空目录需要显式指定递归删除。全局指令先于项目指令读取。`skills/` 和 `plugins/` 用于存放文件，创建目录不会自动运行插件。

会话菜单和移动端聊天顶栏都可用「在文件夹显示」打开所属工作区。支持联网搜索的模型默认使用搜索，关联工作区且支持工具调用的模型默认获得文件工具。文件工具可查看目录位置及列表，创建、重命名和移动子文件夹，以及读取、搜索和修改文本文件。可执行的操作由 Android 授权和文件提供方决定。

Android 工作区对话中的 DeepSeek 联网搜索和网页阅读由应用单独向同一模型服务发起请求。主对话将搜索、阅读和文件操作作为客户端工具调用，用户所选的推理等级照常生效。辅助联网请求使用 DeepSeek Flash，可能额外消耗模型用量。

Android 11 及以上可在「设置 → 通用 → 共享存储」打开系统授权页并开启「管理所有文件」。授权后，无论会话是否关联工作区，支持工具调用的模型都能在手机主共享存储中按文件名或文本内容搜索，并读取 UTF-8 文本文件。例如可以问「帮我在下载目录找最近的报错日志并读一下」。共享存储工具只开放搜索与读取，工作区与全局目录另行控制写入。其他应用的私有目录继续由 Android 保护。

也可以通过输入框的附件按钮手动选择文件。使用不支持附件上传的模型时，Android 版可将所选 UTF-8 文本文件的内容插入草稿，由用户决定是否发送。

普通回复和文件工具任务由前台服务接收或执行，锁屏期间服务与 WebView 独立运行。文件工具步骤记录在应用私有存储。Android 强制停止应用会结束正在运行的任务。

连接测试设备后，可以验证 App 启动、数据保存和熄屏期间的文件工具任务。

```powershell
.\gradlew.bat installDebug installDebugAndroidTest
& "$env:ANDROID_HOME/platform-tools/adb.exe" shell am instrument -w app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
```

## 开发协作

提交标题、拆分原则和验证要求见[开发指南](CONTRIBUTING.md)。

计划和完成状态见[待办](TODO.md)。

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

运行时上下文会告知模型全局目录的位置和权限。无工作区时也能使用 `~/.dsh/` 路径，读写使用已授予的权限。工作区和全局目录都支持删除子目录，非空目录需要显式指定递归删除。全局指令先于项目指令读取。创建 `plugins/` 目录不会自动运行插件。

### 技能

将 `SKILL.md` 放在工作区的 `.dsh/skills/review/` 或全局的 `~/.dsh/skills/review/`，也可以直接使用 `skills/review.md`。工作区的同名技能优先。示例文件如下。

```markdown
---
name: review
description: 审查代码变更和测试覆盖情况
---
先检查变更涉及的文件，按问题严重程度列出审查结果。
```

模型先收到技能名称和简介，匹配任务时可调用 `skill` 加载正文。用户也可以输入 `/review 检查这次变更` 直接加载，命令与其他文字之间用空白分隔。使用 `disable-model-invocation: true` 可关闭模型主动加载，使用 `user-invocable: false` 可关闭斜杠调用。技能内容会随请求发给当前模型。

### 图片与交付

开启模型的图片输入能力后，模型可以用 `read_image` 读取已授权目录内的 PNG、JPEG、WebP 或 GIF。图片解码后最长边限制为 1568 像素，动画取静态帧。应用在本机保留已发送的图片快照，后续轮次按当前分支回放，不重新读取已变更的原文件。快照缓存上限为 128 MiB，回放优先保留近期图片。缓存失效或模型不支持图片时保留文字结果。导出会话不包含这些快照及其本地引用。

模型可用 `present` 一次交付 1 到 4 个现有文件。回复结束后点击文件卡片，通过 Android 查看器只读打开原文件的当前版本。目录重新绑定、权限失效或文件被移动后，原卡片可能无法打开。

### 工作区工具

会话菜单和移动端聊天顶栏都可用「在文件夹显示」打开所属工作区。支持联网搜索的模型默认使用搜索，关联工作区且支持工具调用的模型默认获得文件工具。文件工具可查看目录位置及列表，创建、重命名和移动子文件夹，以及读取、搜索和修改文本文件。可执行的操作由 Android 授权和文件提供方决定。

工作区任务不再固定在第 12 步中止。模型结束工具调用、用户取消或请求失败时停止；长任务可能继续消耗模型用量。连续相同的工具调用在第 3、5、8 次提醒模型调整做法。同一步相邻的 read、glob、grep 最多三个并行，按请求顺序返回。写入、MCP 等其他调用保持串行。

模型可通过 `read` 按行读取 UTF-8 文件（行号从 1 开始，默认及最多 2000 行，单行预览最多 2000 个 UTF-16 单元，正文窗口 50 KiB，不计行号）。`glob` 在可直读目录使用原生路径匹配，包含隐藏文件，跳过 .git、.hg、.svn、.bzr、.jj、.sl，按修改时间由早到晚最多展示 100 条。SAF 兼容模式使用目录查询返回的时间，时间未知的文件排在最后。工作区和全局目录搜索默认 30 秒超时，共享存储搜索为 10 秒，超时会提示缩小范围。搜索不会建立写入所需的文件版本记录。读取按块扫描，超长行只缓存预览所需的前缀，仍扫描到文件末尾以计算行数和内容摘要。

`grep` 在可直接读取的本地目录使用 Rust JNI 调用 ripgrep 的 grep-regex、grep-searcher 和 ignore 库。系统主存储工作区需同时拥有目录读取授权和共享存储管理权限。最多并行使用 6 个搜索线程，默认跳过隐藏文件，处理目录内的 .rgignore、.ignore 和 Git 仓库中的 .gitignore，不跟随符号链接。默认预览最多 250 条匹配，单行预览最多 2000 字节。仅有 SAF 权限、原生库缺失或直接读取失败时回退到 Kotlin 搜索，使用 Android 正则，最多并发读取 6 个文件、遍历 5000 项，忽略规则与原生模式有差异。

对话末尾的「已编辑文件」显示本轮净变化。点击文件可全屏查看新旧行号、增删标记和三行上下文，支持自动换行和翻页。新差异保存在本机应用私有目录，会话仅记录统计和引用，打开时按页加载，每页最多 240 行。单行超过 49152 个 UTF-16 单元会截断预览。启动工作区请求时按新旧顺序保留最近约 128 MiB 的差异文件。导出会话不包含新差异正文，跨设备导入或本机清理后可能仅有统计。旧会话内嵌的差异仍可查看。差异元数据不发送给模型。

搜索会先收集结果，再按条数与消息字节预算生成预览。超出预览的格式化结果保存在应用私有目录，模型可用当前分支的引用调用 `read_tool_output`，从 offset 0 开始按 nextOffset 分页读取。单次格式化搜索数据预算约 20,000,000 字节，超过时提示缩小搜索范围。原生 grep 从授权根目录继承父级忽略规则。文件工具取消 13 层限制，工作区相对路径最长 4096 个字符。Android 请求选项 searchTimeoutMs 可调整搜索超时，sampleOverCapGlobResults 可开启顶层分组采样，默认按 DSH 预设关闭。

原生搜索构建使用 NDK 28.2.13676358（也可设置 ANDROID_NDK_HOME）及 Rust 1.90 或更高版本。先运行 `rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android`。Gradle 检测到 NDK 和 Cargo 后会自动编译并打包四种 ABI。可在 android/local.properties 中指定 search.ndk、search.cargo 和 search.rustup，分别对应 NDK、CARGO_HOME 和 RUSTUP_HOME 目录。无工具链或指定 `-PskipNativeSearch` 时仅打包 Kotlin 实现。

`write` 创建或覆盖文件，`edit` 局部替换，`apply_patch` 可在同一授权根下新增、修改、移动和删除多个文件。修改已有文件前需先读取。同一会话的后续回复可继承当前分支的版本记录，写入前会重新校验内容摘要，写入后更新记录。内存中最多保留 128 个回复快照，每个快照最多 256 个文件版本。进程重启或记录淘汰后需重新读取。文本修改上限为每个文件 8 MiB，缺少的父目录在写入时自动创建。补丁更新依次尝试精确匹配、忽略尾部空白、忽略首尾空白、归一化常见 Unicode 标点和空格。每一轮取首个匹配位置，按 LF 匹配，编辑和补丁写回时按原文前 4096 个字符中的多数换行风格恢复 CRLF 或 LF。移动文件也需至少一个补丁块，可仅包含上下文行。同一补丁可连续操作同一文件，预检按顺序模拟修改并汇总错误，任一预检失败都不会写入。执行中遇到错误时保留已完成的修改，报告失败或状态未知的操作及未执行项。直接访问公共存储的全局目录使用临时文件原子替换，SAF 写入失败时尝试恢复旧内容。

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

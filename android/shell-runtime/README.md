# just-bash Android 执行通道

Gradle 将 worker.mjs 及 just-bash 的许可证打包到应用 assets/shell。仅 androidTest APK 包含 fixtures/cases.json。打包使用 browser 入口，禁用依赖 Node zlib 的压缩功能。脚本运行在独立 WebView 创建的临时 Worker 内，不提供聊天页面的 Android 桥。WebView 要求多进程支持，不能保证它与聊天页面使用不同的渲染进程。

加载器空闲 60 秒或收到系统内存回收通知后释放。每条脚本独立创建 Worker 和内存文件系统，执行异常或取消时销毁加载器。脚本执行限时 30 秒，文件服务最多往返 2,048 次，共 32,768 项操作，普通目录和消息累计上限 12 MiB，文本和二进制文件的快照合计上限 8 MiB，单个文件最多 2 MiB，最多 96 项变更、4 MiB 写回。这些限制不等同于系统级内存配额。

静态加载页通过 [WebView 本地资源拦截](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) 读取 APK 内的 worker.js。每次加载使用单独的随机域名，只允许四个本地路径，禁用 WebView 联网。调用 Python 时按需加载 [CPython WASM](https://www.npmjs.com/package/@webpodjs/tool-cpython) 和标准库，使用 [WASI](https://github.com/bjorn3/browser_wasi_shim) 提供内存文件系统。JavaScript 命令由 [QuickJS](https://github.com/justjake/quickjs-emscripten) 执行。解释器只接收当前目录的文件副本，写回与其他脚本共用审批和版本核验。

文件桥保留普通 UTF-8 文本和 BOM。含零字节或无效 UTF-8 的文件用带 `bytes` 字段的 Base64 对象传输，配额按解码后的字节计算。删除使用 `text: null`，空文件使用空字符串。Python 以二进制模式读写文件，标准库 `zipfile` 可处理压缩包。QuickJS 内单独加载 Buffer 实现，`fs.readFileSync(path, null)` 对任意文件返回原始字节。脚本可用二进制管道及重定向，传回聊天的最终输出仍按文本展示。

## 复测

使用 Node 24、Android SDK 和已解锁的测试模拟器。在仓库根目录执行下列 PowerShell 命令。

```powershell
npm ci --prefix android/shell-runtime --ignore-scripts
node --test android/shell-runtime/*.test.mjs
Set-Location android
.\gradlew.bat :app:testDebugUnitTest
.\verify.ps1 -Serial emulator-5582 -Group Core
.\verify.ps1 -Serial emulator-5582 -Group Storage -SkipBuild
.\verify.ps1 -Serial emulator-5582 -Group Recovery -SkipBuild
```

选择已解锁的专用设备，替换上面的序列号。[验证脚本](../verify.ps1)安装隔离的验证版，不会替换日常安装包。首次构建后如果修改源码，需去掉 `-SkipBuild` 重新构建。

- `Core` 覆盖解释器、权限、审批、文件冲突、取消、通配符、后台任务、离线 Python 和 JavaScript、二进制管道与 ZIP 条目修改，以及本地 Git 查询、合并、拣选、撤销、变基和冲突处理。
- `Storage` 操作系统文件选择器，验证 SAF 工作区读写。会报告连续三次 `git status`、仓库操作及初始化与分支操作的耗时，便于在同一设备上比较。
- `Recovery` 在写入一半时强制停止验证版，按原目录授权、内容摘要和记录进度恢复文件，确认不会覆盖其他程序的后续修改。

`Core` 在设备上构建包含 640 个跟踪文件的打包仓库，检查按需读取、状态查询和差异。JVM 用例通过开发机的 Git 生成含 OFS_DELTA 和 REF_DELTA 的大 pack，并检查损坏数据。Node 测试对 1,027 个文件验证往返次数及传输量。目录按 16 条、工作区对象摘要按 64 条合并，最多同时在途 8 批。每个路径在 Android 端独立校验。

SAF 脚本在一次读取阶段内按目录 ID 复用目录项，最多缓存 1,024 个目录、共 40,000 项。审批后会重新查询目录并复核文件、锁和分支状态。实际写入时重新解析路径。

Git 对照测试需要开发机安装 Git。测试在临时仓库中比较对象打包前后的查询结果，验证暂存、恢复、提交、分支切换和快进合并，交叉验证原生 Git 与内置 Git 的 stash 保存和恢复，逐项比较 `--index` 恢复后的工作区差异、暂存区差异和文件状态，对照原生 Git 检查 `reset --soft` 和 `reset --mixed` 后的分支、暂存区与工作区，验证 HEAD 和本地分支的 reflog 及按编号恢复，并运行 `git fsck`。Android 用例在本地及 SAF 目录检查审批、冲突、stash 保存与恢复和分支切换结果。本地测试还模拟切换分支时 HEAD 写入失败及重置时分支指针写入失败，检查工作区、索引、reflog 和 ORIG_HEAD 的回滚结果。修订提交的用例检查原作者、提交者、父提交、暂存区与未暂存文件，并在相同提交者时间下与原生 Git 对照提交 ID。Android 用例还检查修订前的审批、审批期间分支变化及写入失败后两个 reflog 的回滚。查询不会刷新索引。Git 写入先在 Worker 内生成候选内容，Kotlin 复核授权、文件版本和写入路径后才发布对象及索引或分支指针。工作区文本恢复走原有脚本变更流程。

## 写入边界

模型只需提供命令。解释器通过 Worker 消息队列请求列目录和读取文件，Kotlin 校验映射路径，按当前会话授权返回内容。每次调用的内存文件系统在第一次访问时载入数据。输出必须有对应的已校验文件版本（新文件为不存在），先复核权限与版本，再写目标和删除源文件。应用私有目录中的撤销记录支持失败回滚和中断恢复。多个文件对其他应用仍可能逐个可见。需要审批的后台写入会拒绝，前台审核会列出计划变更。普通命令和原生 sh 不使用此通道。

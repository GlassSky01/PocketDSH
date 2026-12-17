# just-bash Android 执行通道

Gradle 将 worker.mjs 及 just-bash 的许可证打包到应用 assets/shell。仅 androidTest APK 包含 fixtures/cases.json。打包使用 browser 入口，禁用依赖 Node zlib 的压缩功能。脚本运行在独立 WebView 创建的临时 Worker 内，不提供聊天页面的 Android 桥。WebView 要求多进程支持，不能保证它与聊天页面使用不同的渲染进程。

加载器空闲 60 秒后释放。每条脚本独立创建 Worker 和内存文件系统，执行异常或取消时销毁加载器。脚本执行限时 30 秒，文件服务最多往返 2,048 次，共 32,768 项操作，普通目录和消息累计上限 12 MiB，文本快照上限 8 MiB，单个文件最多 2 MiB，最多 96 项变更、4 MiB 写回。这些限制不等同于系统级内存配额。

静态加载页通过 [WebView 本地资源拦截](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) 读取 APK 内的 worker.js。每次加载使用单独的随机域名，只允许四个本地路径，禁用 WebView 联网。调用 Python 时按需加载 [CPython WASM](https://www.npmjs.com/package/@webpodjs/tool-cpython) 和标准库，使用 [WASI](https://github.com/bjorn3/browser_wasi_shim) 提供内存文件系统。JavaScript 命令由 [QuickJS](https://github.com/justjake/quickjs-emscripten) 执行。解释器只接收当前目录的文本副本，写回与其它脚本共用审批和版本核验。

## 复测

使用 Node 24、Android SDK 和已解锁的测试模拟器。在仓库根目录执行下列 PowerShell 命令。

```powershell
npm ci --prefix android/shell-runtime --ignore-scripts
node --test android/shell-runtime/*.test.mjs
Set-Location android
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e justBash true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
adb shell am instrument -w -e justBash true -e workspaceOnly true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
adb shell am instrument -w -e guests true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
adb shell am instrument -w -e gitScale true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
```

第一组用例覆盖解释器、读写权限、拒绝和批准、文件冲突、退出码、取消、通配符输入、新建输出、拒绝未声明输出及后台任务。审批采用回调模拟。第二组操作系统文件选择器，验证 SAF 工作区读写。以输出中的 PASS 判断测试成功。SAF 用例会报告连续三次 `git status`、仓库操作及初始化与分支操作的耗时，便于在同一设备上比较。

第三组在设备上构建包含 640 个跟踪文件的打包仓库，检查按需读取、状态查询和差异。JVM 用例通过开发机的 Git 生成含 OFS_DELTA 和 REF_DELTA 的大 pack，并检查损坏数据。Node 测试对 1,027 个文件验证往返次数及传输量。目录按 16 条、工作区对象摘要按 64 条合并，最多同时在途 8 批。每个路径在 Android 端独立校验。

SAF 脚本在一次读取阶段内按目录 ID 复用目录项，最多缓存 1,024 个目录、共 40,000 项。审批后会重新查询目录并复核文件、锁和分支状态。实际写入时重新解析路径。

Git 对照测试需要开发机安装 Git。测试在临时仓库中比较对象打包前后的查询结果，验证暂存、恢复、提交、分支切换和快进合并，交叉验证原生 Git 与内置 Git 的 stash 保存和恢复，逐项比较 `--index` 恢复后的工作区差异、暂存区差异和文件状态，对照原生 Git 检查 `reset --soft` 和 `reset --mixed` 后的分支、暂存区与工作区，验证 HEAD 和本地分支的 reflog 及按编号恢复，并运行 `git fsck`。Android 用例在本地及 SAF 目录检查审批、冲突、stash 保存与恢复和分支切换结果。本地测试还模拟切换分支时 HEAD 写入失败及重置时分支指针写入失败，检查工作区、索引、reflog 和 ORIG_HEAD 的回滚结果。修订提交的用例检查原作者、提交者、父提交、暂存区与未暂存文件，并在相同提交者时间下与原生 Git 对照提交 ID。Android 用例还检查修订前的审批、审批期间分支变化及写入失败后两个 reflog 的回滚。查询不会刷新索引。Git 写入先在 Worker 内生成候选内容，Kotlin 复核授权、文件版本和写入路径后才发布对象及索引或分支指针。工作区文本恢复走原有脚本变更流程。

## 写入边界

模型只需提供命令。解释器通过 Worker 消息队列请求列目录和读取文件，Kotlin 校验映射路径，按当前会话授权返回内容。每次调用的内存文件系统在第一次访问时载入数据。输出必须有对应的已校验文件版本（新文件为不存在），先复核权限与版本，再写目标和删除源文件。多个文件不具备事务原子性。需要审批的后台写入会拒绝，前台审核会列出计划变更。普通命令和原生 sh 不使用此通道。

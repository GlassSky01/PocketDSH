# just-bash Android 执行通道

Gradle 将 worker.mjs 及 just-bash 的许可证打包到应用 assets/shell。仅 androidTest APK 包含 fixtures/cases.json。打包使用 browser 入口，禁用依赖 Node zlib 的压缩功能。脚本运行在独立 WebView 创建的临时 Worker 内，不提供聊天页面的 Android 桥。WebView 要求多进程支持，不能保证它与聊天页面使用不同的渲染进程。

## 复测

使用 Node 24、Android SDK 和已解锁的测试模拟器。在仓库根目录执行下列 PowerShell 命令。

```powershell
npm ci --prefix android/shell-runtime --ignore-scripts
Set-Location android
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e justBash true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
adb shell am instrument -w -e justBash true -e workspaceOnly true app.pocketdsh.test/app.pocketdsh.WorkspaceLockVerification
```

第一组用例覆盖解释器、读写权限、拒绝和批准、文件冲突、退出码、取消、通配符输入、新建输出、拒绝未声明输出及后台任务。审批采用回调模拟。第二组操作系统文件选择器，验证 SAF 工作区读写。以输出中的 PASS 判断测试成功。

## 写入边界

模型传入的 script_files 只在 Kotlin 侧解析，支持声明尚不存在的输出文件。脚本仅获得预选文本快照。返回时再次检查所有输出路径、读写权限和输入版本，先写目标再删源文件。多个文件的持久化不具备事务原子性。需要审批的后台写入会拒绝，前台审核会列出计划变更。普通命令和原生 sh 不使用此通道。

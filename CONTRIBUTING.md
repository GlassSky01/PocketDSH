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

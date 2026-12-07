# PocketDSH

PocketDSH 的 Web 聊天界面基于 [DeepSeek Chat Demo](https://github.com/deepseek-ai/chat-demo/tree/cdf9617c5f265d58e0e1805635b2c10a3d41284d)。上游采用 MIT 许可证，见 [LICENSE](LICENSE)。

```powershell
pnpm install --frozen-lockfile
npm run dev -- --port 4176 --host 127.0.0.1
npm run build
```

旧原型的本地会话会在同一浏览器、同一站点首次打开时导入，旧附件保留原先记录的文件名。Android 打包、原生密钥存储和锁屏任务执行见 [TODO.md](TODO.md)。

「设置 → 模型」参考 [DeepSeek Harness 的模型设置源码](https://github.com/deepseek-ai/deepseek-harness/tree/da0d9842537f4ce472691d53ad9467eaa5a0b0a8/packages/client/ui-settings-models)。该项目采用 MIT 许可证。PocketDSH 浏览器版支持 DeepSeek API、OpenAI Chat Completions 和 Anthropic Messages，第三方连接目前只发送文本，模型选项保存在浏览器。

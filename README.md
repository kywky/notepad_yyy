# Notepad+

一个面向安卓手机的轻量日志查看与文本编辑工具，界面参考 Sublime Text：
打开就是文件，没有首页和侧边栏，剩下全是日志本身。

核心能力：

- 打开任意文件名、任意后缀或无后缀的文本/日志文件，也可打开目录挑选文件
- 多标签查看，打开应用自动恢复上次的标签
- 日志级别上色（ERROR / WARN / INFO / DEBUG），错误行整行淡红底
- 查找即过滤：关键字过滤 + 级别筛选 + 匹配高亮
- 跟随尾部（tail -f）：原生层增量读取，只读文件新增部分
- 查看与编辑分离，编辑模式带行号与光标位置
- 编码检测：UTF-8 / UTF-16 / GBK；保存时按原编码写回，无法表示的字符会报错而不是静默替换
- 保存冲突检测：原文件被其他程序改过时拒绝覆盖
- 50 MiB 大小上限与二进制文件拦截，避免误开大文件或二进制文件
- Android“打开方式”和“分享”进入应用
- 打开 HTTP/HTTPS 地址的文本文件（局域网日志服务、接口返回等），支持 Range 增量跟随
- SSH 连接服务器：SFTP 读/写远程文件、增量跟随、浏览目录、执行命令看输出（如 journalctl）
- SSH 主机密钥首次信任后锁定，变更会拒绝连接；保存的密码/私钥用 Android Keystore 加密

前端是单个自包含的 `index.html`（约 45 KB，无框架、无运行时依赖），
原生层是 Capacitor + 自写文件插件。整个 APK 约 3 MB。

## 本地开发

```sh
npm install
npm run dev
```

开发地址：`http://localhost:5173/`（浏览器里是演示模式，文件操作走示例数据）

## 构建

```sh
npm run build          # 输出 dist/
npm run android:sync   # 构建并同步到 Android 工程
npm run android:apk    # debug APK
npm run android:release # release APK（R8 收缩，未签名）
```

APK 输出位置：

```txt
android/app/build/outputs/apk/debug/app-debug.apk
android/app/build/outputs/apk/release/app-release-unsigned.apk
```

GitHub Actions 会在推送到 main 时自动构建兼容测试 APK 并发布到 Releases，
同时验证 release 构建（R8 + 资源收缩）能通过。

最新测试 APK：

```txt
https://github.com/kywky/notepad_yyy/releases/latest/download/app-debug.apk
```

项目状态、架构和后续计划见 [项目交接文档](docs/PROJECT_HANDOFF.md)，
操作方法见 [简明使用说明](docs/USER_GUIDE.md)。

# GitHub Star Radar

一款轻量级的 GitHub 每日 Star 飙升榜监测服务与安卓原生客户端。服务端每日定时抓取 24 小时 Star 增长最快的开源项目并自动生成中文简介，安卓端通过全链路 HTTPS 加密通信、内置浏览器与无谷歌框架依赖的定时通知推送，让你在手机上第一时间发现热门项目。

## 核心特性

- **每日飙升榜监测**：后端通过 `systemd timer` 每天定时抓取 GitHub Trending Daily，支持 GitHub Search API 自动兜底，并以 SQLite 持久化历史快照。
- **全链路 HTTPS 与安全加固**：
  - 服务端通过 Caddy 自动签发并续期 TLS 证书，后端 API 仅监听本机回环地址。
  - 安卓端禁止明文 HTTP（`cleartextTrafficPermitted="false"`）与系统备份（`allowBackup="false"`）。
  - 编译期通过 `generateEncryptedEndpoints` 使用 **AES-256-GCM + 异或掩码密钥** 加密所有后端端点与更新通道地址，结合 R8 混淆与日志裁剪，UI 与 APK 明文中不暴露任何服务器地址。
- **全 App 内浏览与一键翻译**：
  - 点击任意项目直接在内置 WebView 浏览器中查看，拦截外部浏览器跳转，支持手势/按键返回与进度条。
  - 榜单页支持一键切换「中文 / 原文」简介，内置浏览器支持一键将英文项目页主要内容实时翻译为中文并随时还原。
- **无谷歌框架每日推送**：基于 Android `WorkManager` 后台定时拉取当日摘要并弹出通知栏提醒，适配国产安卓 ROM（设置页内置电池优化白名单快捷入口）。
- **三平台并发测速 OTA 更新**：应用内检测更新时自动从 GitHub、Gitee、GitCode（含加速节点）拉取清单，并发探测各通道下载速度后选择最快通道下载，并执行 SHA-256 完整性校验与一键安装。

## 仓库结构

```text
github-star-radar/
├── server/                 # FastAPI + SQLite 轻量后端（常驻内存 < 40MB）
│   ├── app/
│   │   ├── main.py         # REST API（榜单、摘要、批量翻译、健康检查）
│   │   ├── fetcher.py      # GitHub Trending 抓取、Search 兜底与中文翻译
│   │   └── db.py           # SQLite 快照存储与自动表结构迁移
│   ├── requirements.txt
│   └── .env.example
├── deploy/                 # 自动化部署与三平台发版脚本
│   ├── deploy_oracle2.ps1  # 上传并部署后端与 Caddy HTTPS
│   ├── setup_oracle2.sh    # Linux 端安装 venv、systemd 服务/定时器与 Caddy
│   └── publish_ota.ps1     # 一键同步 GitHub / Gitee / GitCode 代码、Tag 与 Release APK
├── android/                # 安卓原生应用（Kotlin + Jetpack Compose + Material 3）
│   ├── app/build.gradle.kts
│   └── secrets.properties.example
└── ota/
    └── latest.json         # 三平台 OTA 更新清单
```

## 快速开始

### 1. 部署后端（Ubuntu / Debian）
1. 在 `deploy/` 目录下创建本地配置文件 `deploy.local.env`（已加入 `.gitignore`，不会提交）：
   ```env
   HTTPS_DOMAIN=your-domain.example.com
   ```
2. 确保服务器公网放行 TCP `80` 与 `443` 端口（用于 Caddy 自动申请 HTTPS 证书）。
3. 运行部署脚本：
   ```powershell
   .\deploy\deploy_oracle2.ps1 -HostAlias your-ssh-host
   ```

### 2. 编译安卓 Release APK
1. 复制 `android/secrets.properties.example` 为 `android/secrets.properties` 并填入你的 HTTPS 后端地址：
   ```properties
   RADAR_BASE_URL=https://your-domain.example.com
   RADAR_API_KEY=
   OTA_OWNER=boyazz
   OTA_REPO=github-star-radar
   ```
2. 准备好签名配置文件 `android/keystore.properties` 与 `.keystore` 密钥库（均已被 `.gitignore` 排除）。
3. 使用 JDK 17 与 Android SDK 35 编译加固版 Release APK：
   ```powershell
   cd android
   .\gradlew.bat assembleRelease
   ```
   编译产物自动归档至 `releases/GitHubStarRadar-v<version>.apk`。

### 3. 三平台同步发布（GitHub / Gitee / GitCode）
```powershell
powershell -ExecutionPolicy Bypass -File .\deploy\publish_ota.ps1 `
  -ApkPath .\releases\GitHubStarRadar-v1.1.0.apk `
  -VersionCode 2 `
  -VersionName "1.1.0" `
  -ReleaseNotes "升级 HTTPS 加密通信、内置浏览器、中英翻译、APK 安全加固与三平台并发测速更新"
```

## 下载安装

前往本仓库的 **Releases** 页面下载最新 `GitHubStarRadar-v*.apk` 安装即可；后续新版本可直接在 App「设置 → 检查应用更新」中通过三平台最快通道自动下载升级。

## 开源协议

MIT License

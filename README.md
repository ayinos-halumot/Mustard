<div align="center">

<img src="app/src/main/res/drawable/icon.png" width="120" alt="芥子 Mustard" />

# 芥子 · Mustard

**YunX 的插件版 —— 粘贴分享链接，直接高速下载**

</div>

***

## 这是什么

芥子（Mustard，包名 `com.mustard.app`）是一个开源的 Android 网盘 / 视频分享链接解析与下载应用。粘贴一条分享链接，它会识别平台、交给对应插件解析出直链或媒体列表，然后多线程分片下载；图片 / 视频 / 音频还能直接在线预览播放。

当前版本：**2.0.0（versionCode 41）**。

## 当前状态

- **插件化**
  - **媒体解析只认插件**：运行期命中 `type = media` 的插件后交给插件解析，不再回落到宿主内置的视频解析器；没有可用插件时会明确提示去安装。
  - **网盘优先走插件**：已安装的 `type = drive` 插件命中链接时由插件接管分享解析与取直链；没有匹配的网盘插件时，仍可回退到宿主内置的网盘仓库。网盘插件链路只提供列目录与取直链，**不支持转存到自己网盘**（宿主会给出明确失败原因）。
  - **APK 不内置插件包**：当前版本不随安装包附带插件；首次使用需在应用内从官方插件库或本地 `.mustard` 包安装。
- **插件管理**：底部「插件」页可搜索、拖拽排序、从文件安装、管理来源库、查看/修改插件设置、管理登录与多账号，以及查看最近调用记录（每个插件最多 20 条）。
- **插件来源**：默认来源为 Mustard 官方库，地址指向 `raw.githubusercontent.com`（无 CDN 缓存，发版后能立即看到新版本）；旧版遗留的 jsDelivr 来源会自动迁移到 raw 地址。进入插件页时会自动检查更新（6 小时内只查一次），也可手动检查或按来源库批量更新。
- **插件版本与测试版开关**：插件版本支持 `大.次.小` 正式版与 `大.次.小-devN` 测试版（N 为正整数，如 `1.12.0-dev3`），旧整数 `N` 仍归一为 `1.N.0`（`11` → `1.11.0`）。比较时先比大.次.小；同核心 `1.12.0-dev3 < 1.12.0-dev4 < 1.12.0`，dev 数字按数值比较（`dev10 > dev2`），不同核心按原三段（`1.12.0 < 1.13.0-dev1`）。「设置 → 网络与更新 → **接受测试版插件（-devN）**」默认关闭：关闭时来源库列表不显示测试版，自动检查、单插件和来源库「检查并更新」都跳过测试版，从文件安装测试版会弹出确认框（确认按钮为红色 error）；已装的测试版仍可升级到更高的正式版。打开后测试版正常出现在列表与更新里，从文件安装不再弹出该确认。
- **登录体系**：每个插件维护独立的多账号列表（Cookie + `extra` 令牌，如 token / deviceId）。登录入口由 `plugin.json` 的 `login` 配置决定：
  - 配置驱动的通用登录页：账号密码（单步或多步）、短信验证码、网页登录 + 自动抓 Cookie / 页面令牌、手动填 Cookie；
  - 插件自带登录页（`login.mode = "page"`）：仅对来自 Mustard 官方库的插件开放，其他来源会回落到通用登录页；
  - 插件账号保存在应用私有数据中，仅存本机；当前版本为明文存储（WebView Cookie、应用私有 SharedPreferences），导出的认证备份可用自设密码以 AES-GCM 加密。
- **能力层**：插件通过 `window.mustard` 调用宿主的 HTTP 代理（支持 base64 / 字符集 / 重试 / Range / 私网开关）、批量请求、会话读写、插件私有 KV、隐藏 WebView 求值（v2：UA / 等待条件 / 网络 hook / Cookie 注入）、可见授权 WebView、交给宿主下载器、Cookie 读取、进度与取消、设置项、能力自证等；权限未声明即拒绝。
- **下载与预览**：Range 分片并发 + 断点续传；逐请求携带插件给出的请求头；支持 HLS、音视频分轨合轨、实况图 / 动图；网盘内的文本文件也能在线打开。
- **认证备份**：支持导出 / 导入网盘与视频平台的登录态，导出的备份可以设置密码加密（AES-GCM，密钥由密码派生）。

## 和 YunX 的关系

**芥子基于 YunX 源码改造**：把站点解析与网盘 HTTP 编排从主工程里拆出来，改以**插件**形式从独立仓库安装、按需启用。

- 上游 YunX：`https://github.com/CYQawa/YunX`（AGPL-3.0）
- 本项目：`https://github.com/ayinos-halumot/Mustard`
- 插件库：`https://github.com/ayinos-halumot/Mustard-Plugins`

因为源自 AGPL-3.0 项目，本仓库继续以 **AGPL-3.0** 发布（见[许可](#许可)），并保留上游版权与许可声明。

## 功能

- **媒体链接解析（由 10 个媒体插件提供）** —— AcFun、哔哩哔哩、抖音、快手、微博、小红书、微信公众号、Pixiv、Instagram、X（推特）
- **网盘分享链接解析（由 10 个网盘插件提供）** —— 夸克、UC、迅雷、百度、139、123、115、光鸭、蓝奏云、蓝奏云优享版
- **高速下载** —— Range 分片并发 + 断点续传，任务保存请求头与固定分片规划
- **在线预览与播放** —— 图片 / 视频 / 音频直接播放（逐请求带 Referer / Cookie），网盘内的文本文件也能打开
- **音视频合轨** —— 哔哩哔哩等分轨内容在应用内合轨，不依赖外部 ffmpeg
- **多账号 / 多平台登录** —— 每个插件独立的多账号登录态，支持通用登录引擎与插件自带登录页
- **认证备份** —— 可选密码加密的 AES-GCM 导出 / 导入
- **插件体系** —— 解析器与网盘实现以插件形式安装、更新、停用；插件库见下

## 插件库

插件库仓库：

```
https://github.com/ayinos-halumot/Mustard-Plugins
```

应用内默认插件来源（`index.json` 地址，应用会自动添加）：

```
https://raw.githubusercontent.com/ayinos-halumot/Mustard-Plugins/main/dist/index.json
```

应用内路径：**底部「插件」页** → 「来源库」浏览安装，或「从文件安装」选择 `.mustard` 包。
安装后展开插件卡片的账号菜单即可登录 / 切换 / 删除账号；卡片菜单的「插件设置」可修改设置并查看最近调用记录。

插件包的格式、字段、权限与桥 API 见 [插件开发指南](https://github.com/ayinos-halumot/Mustard-Plugins/blob/main/docs/插件开发指南.md)。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 36、minSdk 24、targetSdk 34）。

```bash
# 1. 克隆
git clone https://github.com/ayinos-halumot/Mustard.git
cd Mustard

# 2. 编译 debug 包
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

# 3. 单元测试
./gradlew :app:testDebugUnitTest
```

Release 包默认走 R8 混淆 + 资源裁剪；签名由四个环境变量提供（`YUNX_KEYSTORE_FILE` / `YUNX_KEYSTORE_PASSWORD` / `YUNX_KEY_ALIAS` / `YUNX_KEY_PASSWORD`），四项齐备且证书文件存在才会签名，否则产出未签名 APK，不影响构建成功。

Windows 上把 `./gradlew` 换成 `gradlew.bat` 即可。

## 使用

1. 复制网盘或视频的分享链接（带口令也行）；
2. 打开芥子，回到前台会自动提示解析，或直接粘贴进输入框；
3. 首次使用某个平台前，先到**底部「插件」页**从官方来源库安装对应插件；
4. 选文件 → 开始下载 / 在线预览；需要登录的平台在插件卡片里登录。

## 常见问题

**为什么解析时提示没有可用插件？** 先到「插件」页确认对应平台的插件已安装；插件未安装或链接平台不受当前插件支持时不会回落到宿主内置的视频解析器。

**为什么网盘链接还能在未装插件时解析？** 网盘暂保留宿主内置仓库作为插件缺失时的回退；安装对应网盘插件后会优先走插件。

**为什么登录后还提示需要登录？** 确认是在该插件的登录入口完成的登录，并且插件版本为最新；登录态失效时重新登录即可。

**认证数据存在哪？** 只存在本机应用私有数据中（WebView Cookie 罐、应用私有 SharedPreferences）。当前版本插件账号为明文存储；导出认证备份时可用自设密码以 AES-GCM 加密。

**为什么设置里看不到公告？** 本分支没有部署公告服务，远端公告默认关闭（`AnnouncementApi.REMOTE_ENABLED = false`），启动不会拉取任何第三方公告。

## 文档

- [插件开发指南](https://github.com/ayinos-halumot/Mustard-Plugins/blob/main/docs/插件开发指南.md) —— 包结构、`plugin.json` 字段、权限、桥 API、登录配置、调试与踩坑
- [插件仓库约定（AGENTS.md）](https://github.com/ayinos-halumot/Mustard-Plugins/blob/main/AGENTS.md)
- [插件化架构说明](docs/插件化改造方案.md)

## 许可

本项目以 **GNU Affero General Public License v3.0（AGPL-3.0）** 发布，全文见 [LICENSE](./LICENSE)。

它源自 YunX（作者 CYQawa），因此保留上游版权声明与 AGPL-3.0 授权：你可以自由使用、修改、再分发，但**分发修改版时必须同样以 AGPL-3.0 开放源代码**，并保留原有的版权与许可声明。

## 免责声明

本应用仅供个人学习与技术交流使用，请勿用于商业用途。解析与下载的内容版权归原作者所有，使用本应用产生的任何后果由使用者自行承担。

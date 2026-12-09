<div align="center">

<img src="app/src/main/res/drawable/icon.png" width="120" alt="芥子 Mustard" />

# 芥子 · Mustard

**YunX 的插件版 —— 粘贴分享链接，直接高速下载**

</div>

***

## 这是什么

芥子（Mustard，包名 `com.mustard.app`）是一个开源的 Android 网盘 / 视频分享链接解析与下载应用。粘贴一条分享链接，它会识别平台、自动匹配提取码、解析出直链，然后多线程分片下载，图片 / 视频 / 音频还能直接在线预览播放。

## 和 YunX 的关系

**芥子基于 YunX 源码改造**：解析与网盘能力从主工程里拆出来，改以**插件**形式提供（插件从独立仓库安装，按需启用）。

- 上游 YunX：`https://github.com/CYQawa/YunX`（AGPL-3.0）
- 本项目：`https://github.com/ayinos-halumot/Mustard`
- 插件库：`https://github.com/ayinos-halumot/Mustard-Plugins`

因为源自 AGPL-3.0 项目，本仓库继续以 **AGPL-3.0** 发布（见[许可](#许可)）。

## 功能

- **网盘分享链接解析** —— 识别夸克 / UC / 迅雷 / 百度 / 139 / 123 / 115 / 光鸭 / 蓝奏云 / 蓝奏云优享版 的分享链接，自动匹配提取码
- **视频链接解析** —— 抖音 / 快手 / 微博 / AcFun 免登录直出直链；小红书需登录；哔哩哔哩登录后画质更高；Pixiv 支持粘贴浏览器 Cookie
- **高速下载** —— Range 分片并发 + 断点续传，任务保存请求头与固定分片规划
- **在线预览与播放** —— 图片 / 视频 / 音频直接播放（逐请求带 Referer / Cookie），网盘内的文本文件也能打开
- **音视频合轨** —— 哔哩哔哩等分轨内容在应用内合轨，不依赖外部 ffmpeg
- **多账号 / 多平台登录** —— 网盘走 WebView Cookie 或账号密码，凭证以用户口令派生的密钥加密落库，仅存本机
- **认证备份** —— AES-GCM 加密导出 / 导入网盘与视频平台的登录态
- **插件体系** —— 解析器与网盘实现以插件形式安装、更新、停用；插件库见上

## 插件库

插件不随 APK 打包，运行时从插件库拉取索引：

```
https://github.com/ayinos-halumot/Mustard-Plugins
```

应用内路径：**设置 → 插件管理**（可安装本地插件包，也可从插件库浏览安装）。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 36、minSdk 24）。

```bash
# 1. 克隆（含插件子模块时用 --recurse-submodules）
git clone https://github.com/ayinos-halumot/Mustard.git
cd Mustard

# 2. 编译 debug 包
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

# 3. 单元测试
./gradlew :app:testDebugUnitTest
```

Release 包默认走 R8 混淆 + 资源裁剪；签名由四个环境变量提供（`YUNX_KEYSTORE_PATH` / `YUNX_KEYSTORE_PASSWORD` / `YUNX_KEY_ALIAS` / `YUNX_KEY_PASSWORD`），未提供时产出未签名 APK，不影响构建成功。

Windows 上把 `./gradlew` 换成 `gradlew.bat` 即可。

## 使用

1. 复制网盘或视频的分享链接（带口令也行）；
2. 打开芥子，回到前台会自动提示解析，或直接粘贴进输入框；
3. 选文件 → 开始下载 / 在线预览。

想装解析能力，先到 **设置 → 插件管理** 从插件库装对应插件。

## 常见问题

**为什么设置里看不到公告？** 本分支没有部署公告服务，远端公告默认关闭（`AnnouncementApi.REMOTE_ENABLED = false`），启动不会拉取任何第三方公告。

**为什么下载某个网盘失败？** 先确认对应插件已安装且是最新版本；网盘接口变动通常由插件更新解决。

**认证数据存在哪？** 只存在本机应用私有目录，导出时用你自己的口令加密。

## 许可

本项目以 **GNU Affero General Public License v3.0（AGPL-3.0）** 发布，全文见 [LICENSE](./LICENSE)。

它源自 YunX，因此保留上游版权声明与 AGPL-3.0 授权：你可以自由使用、修改、再分发，但**分发修改版时必须同样以 AGPL-3.0 开放源代码**，并保留原有的版权与许可声明。

## 免责声明

本应用仅供个人学习与技术交流使用，请勿用于商业用途。解析与下载的内容版权归原作者所有，使用本应用产生的任何后果由使用者自行承担。

# Pixel IMS Next

[![Release](https://img.shields.io/github/v/release/xin0aini/Pixel-IMS-Next)](https://github.com/xin0aini/Pixel-IMS-Next/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

为 Google Pixel 提供 VoLTE / VoWiFi / VoNR / ViLTE、跨卡备用通话与
每张 SIM 独立的运营商 IMS 开关——通过 Shizuku 激活，无需 root。
app 界面支持**简体中文与英语**（可在 app 内切换）；下方截图为英文界面。

<p align="center">
  <img src="docs/screenshots/home.png" width="180" alt="Pixel IMS Next home">
  <img src="docs/screenshots/sim1.png" width="180" alt="Pixel IMS Next SIM 1">
  <img src="docs/screenshots/sim2.png" width="180" alt="Pixel IMS Next SIM 2">
</p>
<p align="center">
  <img src="docs/screenshots/tiktok.png" width="180" alt="TikTok override country">
  <img src="docs/screenshots/captive.png" width="180" alt="Network validation presets">
  <img src="docs/screenshots/theme.png" width="180" alt="Pixel IMS Next themes">
</p>

[English](README.md)

关键词：Pixel VoLTE VoWiFi Wi-Fi 通话 VoNR ViLTE 跨卡备用通话
Shizuku 运营商配置 Pixel 10 Android 18 TikTok 修复 免 root

## 功能介绍

### 跨卡备用通话与 Wi-Fi 通话
- 一键开启备用通话（跨卡），无本地信号的 SIM 可借另一张卡的流量打
  Wi-Fi 通话。
- 每张 SIM 独立的 Wi-Fi 通话 / 漫游 Wi-Fi 通话开关，每次改动都读回验证。
- 让 iwlan 不走 Google VPN，避免 IMS 流量被 VPN 捕获。
- 地区诊断：运营商按地区拒绝 Wi-Fi 通话时（如 AT&T 在中国大陆）
  明确提示。任何 app 都无法绕过运营商侧的地区封锁。

### 每张 SIM 的运营商 IMS 开关
VoLTE、VoWiFi、VoNR、ViLTE、UT、Cross-SIM、漫游 WFC、USSD over IMS、
5G NSA/SA、NR 信号格、LTE+、APN 编辑解锁——每项都有中文解释，
按 SIM 批量写入并读回验证。支持 Android 18 beta（shell 身份调用
`overrideConfig` 被 CVE-2025-48617 封锁）下经 Instrumentation 代理
写入；该系统上 override 仅当次会话有效，自动启用会在重启后首次
打开 app 时重新应用上次设置。

### 不连接基站
让漫游 SIM 永不驻留本地基站：扫描本地基站，与 SIM 自身的禁止列表
（FPLMN）取交集，手动选网锁定到重合的已拒绝基站，观察约 90 秒确认
不驻留、不回退自动后按这张 SIM 保存，下次秒锁。关闭即恢复自动选网。
每张卡自动识别，不硬编码任何网络。

### 网络修复
- **修复 TikTok 无网络**：将 app 读取的 SIM 国家码覆盖为可选国家
  （默认台湾 `tw`），仅大陆 SIM 需要；不改变基带 MCC/MNC。
- **网络验证修复**：联网验证服务器预设（Google CN / Google /
  Cloudflare / GrapheneOS / Xiaomi / Huawei / vivo / Samsung CN），
  写入后读回验证，内置测速——延迟按快慢颜色高亮显示在每个
  服务器上，方便选最快可达的。
- **运营商档案库**：内置 1,705 条全球运营商档案（AOSP 公开数据），
  卡页自动匹配本卡运营商并显示能力标签与 APN；
  目前仅展示，不写入设置。

### 界面
Jetpack Compose 动画界面：启动动画、弹性按钮与开关、药丸弹窗
选择器、悬浮底部页签（SIM 页签直接显示启用的卡名称，随卡的
启用状态自动增减）。双卡生效功能状态仪表盘、Shizuku / 主题 /
语言药丸按钮、追加不清除的操作日志、六套主题（默认粉蓝白瓷，
另有莫奈取色、珊瑚暖瓷、薄荷青、雾紫、深海蓝；浅色/深色）、
app 内检查 GitHub Releases 更新，界面支持简体中文与英语。
开关开启中保持开启，只有失败才回弹。

## 安装

**支持设备：** Pixel 10 系列，系统为 Android 17 正式版到
Android 18 最新测试版。

从 [Releases](https://github.com/xin0aini/Pixel-IMS-Next/releases)
下载签名 APK，安装 [Shizuku](https://github.com/HSSkyBoy/Shizuku)
（推荐此维护分支——官方版本过于落后，Android 17+ 经常打不开）并启动，
授予 Pixel IMS Next 权限即可，无需 root。

> 不要与其它写 CarrierConfig 的 app（pixel-ims-apn-tuner、
> carrier-ims-for-pixel、Pixel IMS）同时使用：CarrierConfig override
> 是整体替换而非合并，同时写入会互相覆盖。

## 上游思路与标注

本项目合并了三个上游项目的功能思路。**未复制任何上游源码**，
全部在此重新实现。完整声明见 [NOTICE.md](NOTICE.md)，上游版本
pin 见 [docs/upstreams.json](docs/upstreams.json)。

- **Backup-Calling-Fixer-for-Pixel**（Kangwei Zhu，MIT）—
  https://github.com/KangweiZhu/Backup-Calling-Fixer-for-Pixel
  本项目所基于的跨卡 / iwlan VPN 排除原始实现。
- **pixel-ims-apn-tuner**（4plashy-disprized，MIT）—
  https://github.com/4plashy-disprized/pixel-ims-apn-tuner
  IMS 功能矩阵参考。其运营商 APN 数据库（提取自厂商固件）**未**
  包含；本 app 内置的运营商档案库改由 AOSP 公开数据生成
  （apns-full-conf.xml + CarrierConfig + MCC 表，Apache-2.0），
  通用兜底档案遵循 GSMA TS.32 思路，User-Agent / EVS 为厂商中立
  模板。
- **carrier-ims-for-pixel**（ryfineZ，Apache License 2.0）—
  https://github.com/ryfineZ/carrier-ims-for-pixel
  TikTok 修复与网络验证修复的功能思路，全部重新实现；
  未包含任何 Apache-2.0 代码。
- CVE-2025-48617 `overrideConfig` 限制的 Instrumentation 代理
  技术，由 Pixel IMS（kyujin-cho/pixel-volte-patch）推广；
  此处为原创实现。
- UI 设计参考：ui-ux-pro-max-skill 与 apple-design-skill
  （均为 MIT；仅设计参考，未包含代码）。

Shizuku 在运行时用于权限激活，未打包进本项目。

## 许可证

[MIT 许可证](LICENSE)。任何人都可以自由使用、复制、修改、合并、
发布和分发本软件，包括商业用途，只需保留版权与许可证声明；
软件按「现状」提供，不附带任何担保。原始版权 © Kangwei Zhu
予以保留；新增代码 © xin0aini。

Pixel IMS Next 是非官方社区项目，与 Google 无关联、未获其背书。
「Pixel」是 Google LLC 的商标。

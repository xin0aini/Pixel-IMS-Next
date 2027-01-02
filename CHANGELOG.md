# Changelog

Versioning: releases start at **0.1.0** and bump the patch number for each
new release (0.1.1, 0.1.2, ...). Tag each release `vX.Y.Z`; the release
workflow builds the signed APK with that version name, and `versionCode` is
derived from it (0.1.0 → 100, 0.1.1 → 101) so updates install over the
previous version.

## 未发布（test 待推）

- IMS PDN 失败根因诊断：按现有状态信号（IMS 注册/技术、iwlan 网络、ePDG 隧道、驻留网络）逐卡判定卡在哪一层——数据层无可用网络、IWLAN/IKEv2 层 ePDG 被拒（提示地区/HSS/IMEI 白名单）、SIP/IMS 层注册被拒、蜂窝 IMS 层未注册，或蜂窝已注册但 Wi-Fi 路径被拒；主页问题行、SIM 页状态卡与日志（变化时记录）同步显示，中英双语。思路来自 pixel-ims-apn-tuner v1.2.5（MIT，已标注），自有实现，不引入其运营商库，无新增权限。

- 不使用 Wi-Fi 通话的卡不再报警：主页横幅、问题行与 IMS 诊断只针对已启用 Wi-Fi 通话/VoWiFi 的卡（按每卡期望状态判定）；未启用的卡（如蜂窝 VoLTE 正常的漫游卡）主页显示「功能正常」，SIM 页诊断行灰色显示「未启用 Wi-Fi 通话，不做 Wi-Fi 通话检查」，不显示 iwlan/ePDG 状态行。

## 0.1.41-test — 2026-12-27

- 修复运营商补全 StackOverflowError（bundleWithFill 自我递归，改为 ImsFeatures.bundleFor）；APN 写入改走 broker 采用 shell 权限身份（含 WRITE_APN_SETTINGS）并回读验证，仍失败时档案卡显示失败状态并提供复制 APN 参数/跳转系统 APN 设置手动添加，不再假报已验证；补全失败不再标记观察中/已验证，同版本不重复重试、更新后自动重试；移除 QUERY_ALL_PACKAGES 权限（改用 launcher 可见性声明），降低 Play Protect 警告触发因素。

## 0.1.40-test — 2026-12-27

- 运营商数据自动补全（二期+三期合并）：对照已开启的 IMS 开关，自动匹配内置档案并补全 Pixel 缺失的数据（IMS/MMS/XCAP APN、MTU、通用 User-Agent/SIP 模板合并进 CarrierConfig 覆盖）；原厂数据落后（功能开启但 IMS 未注册且档案值不同）先覆盖并快照原厂值，随后后台静默检测 IMS 注册稳定性并结合用户拨号测试判定——拨号成功确认保持，拨号失败或注册不稳定自动回退到仅缺失补全，无测试则 24 小时/重启到期判定；保活组合为观察期前台服务 + 持久化周期任务 + 开机接收器，app 被杀/重启后检测与回退仍可执行；匹配置信低不覆盖，通用兜底不写入；档案卡显示缺失/观察中/已验证/已回退状态并可撤销补全。

## 0.1.39 — 2026-12-26

- 内置全球运营商 IMS 档案库（一期：匹配+展示，不写入）：数据来自 AOSP 公开数据（apns-full-conf.xml + CarrierConfig + MCC 表，Apache-2.0 已标注），1,705 条运营商档案（含 434 条 MVNO 规则）压缩后约 51 KB；卡页新增「运营商档案」卡，按 MCC/MNC + SPN/GID1/IMSI 前缀/ICCID 前缀/运营商 ID 自动匹配，显示名称、国家、能力标签（IMS/XCAP/MMS APN、VoLTE/VoWiFi 等）与上网/IMS APN；匹配不到时显示 GSMA TS.32 通用兜底档案；只使用自动匹配，不提供手动选择。本期不写入任何 APN/CarrierConfig 设置。

## 0.1.38 — 2026-12-26

- 开关开启中不再回弹：点开后保持开启（乐观状态由 pending 保护，状态轮询与开启中的临时回读不再覆盖），只有开启失败（异常/错误事件/回读未确认/写入被拒）才回弹到原状态并在日志提示；成功后等状态刷新确认再解除保护，不连接基站等慢操作全程保持。

- 美化 VPN by Google 排除名单输入框：大圆角、浅粉到白瓷渐变底、粉蓝渐变描边（聚焦时加粗提亮带柔和阴影）、舒适内边距、等宽字体多行输入，新增双语占位提示（每行一个包名，也可用逗号分隔）。

## 0.1.37 — 2026-12-26

- 状态卡标题旁图标改为 5G 信号图标 + WiFi 电话图标（听筒带 Wi-Fi 弧线）两个并排、逐段点亮；右上角 Shizuku/主题药丸左移，去除刷新按钮，语言改为最右边竖向药丸按钮（地球图标，高度与 Shizuku+主题药丸对齐）。

- 网络验证修复弹窗磁贴只显示名称+延迟（不再显示网址），延迟按快慢颜色分级高亮（最快绿、中间黄/橙、最慢红、失败红）；底部弹窗（网络验证/TikTok 国家/主题/语言）磁贴改胶囊药丸形并带逐个弹性入场动效；主页启用已选/恢复原厂两按钮等宽居中占满（修复 weight 传错层级导致靠左）。

- 状态卡图标精简：标题旁 Wi-Fi 图标与信号图标合并为单个组合图标（Wi-Fi 弧线与信号柱同一图形、4G/5G 标注在旁），取消状态卡右上角的大 Wi-Fi/信号/5G 图标组。

- VPN by Google 排除名单改用应用实际图标：通过 PackageManager 读取每个包名的真实图标显示（带缓存、后台加载），取不到时回退 Android 通用图标，不再全部显示通用图标。

- 图标统一：主页左上角图标与启动动画、桌面 app 图标统一为深空轨道图标（深空底+极光轨道环+节点+白色听筒，同一几何绘制），去掉粉蓝块版本。

- 瘦身：APK 从 44 MB 压到 10 MB 内目标——去掉 material-icons-extended（改 material-icons-core + 自有 AppIcons 只含用到的 23 个图标，路径数据来自 Material Icons，Apache-2.0），release 开启 R8 minify + shrinkResources，proguard-rules.pro 保护反射/Shizuku/Instrumentation broker 不被混淆。

- 界面修复：底部弹窗磁贴改紧凑两列（修复 weight 挂错层级导致磁贴拉伸松散）；底部悬浮页签每项等宽、位置与边距按预览修正；测速延迟不再显示在主页卡片外层，改为显示在网络验证修复弹窗的服务器磁贴上（点测速打开弹窗并测速）；图标核对修正（VPN 名单改 Android 图标、主题胶囊图标间距）。

## 0.1.34 — 2026-12-26

- 修复 v0.1.33 Actions 构建失败（compileReleaseJavaWithJavac）：Java 不能 import Kotlin 扩展函数 setContent、不能直接调用 @Composable 函数，改为 ComposeUi.setAppContent 入口；ImsFeatures.ALL 是 List，改用 size()/get(i)。界面与功能与 0.1.33 相同。

## 0.1.33 — 2026-12-26

- 界面用 Jetpack Compose + Material 3 原生重做，尽量接近确认的预览：深粉到浅蓝渐变背景、白瓷玻璃卡片、标题渐变图标块、状态卡呼吸 ✓ 与 Wi-Fi/信号柱/5G 图标组、功能胶囊、粉紫渐变启用按钮、行图标块+浅蓝开关、悬浮胶囊页签（卡名、按启用卡自动增减）、主题/国家/网络验证玻璃底部弹窗。动画：冷启动极光启动动画、按钮弹性、开关弹性光效、页签滑动、卡片上浮、信号逐段点亮（尊重系统动画缩放）。功能逻辑（Shizuku/broker/不连接基站/Captive 预设/自动启用/自动更新/双语/六主题）全部保留，只换 UI 层。
- 修复测速无延迟显示：结果此前只写日志、当前页看不到；现并行测速、结果直接显示在网络验证卡内（每台服务器延迟 ms、快到慢排序、非 204 显示耗时+HTTP 码、不可达显示异常类型），日志同步记录。

## 0.1.32 — 2026-12-26

- 修复闪退：底部弹窗（主题/TikTok 国家/网络验证预设）打开即崩——sheetIn 无条件递归调用自身且从未 show 弹窗，现已修复；开关回调加异常保护，失败只记日志不闪退。
- 界面对齐预览原型：每行左侧白色圆角图标块（自绘线条图标，非 emoji）、启用已选粉紫渐变按钮、开关开启鲜明浅蓝/关闭白瓷（自绘轨道）、状态卡 Wi-Fi 弧线自绘+信号柱+5G 成组、标题区应用图标块、卡片玻璃渐变与投影。

## 0.1.31 — 2026-12-26

- 界面动画升级：冷启动极光轨道启动动画；每个按钮弹性缩放+涟漪，开关弹性滑动带光效，页签滑动带惯性与轻微 3D 倾斜，卡片逐张上浮入场，底部弹窗玻璃升起，状态卡 ✓ 呼吸发光、信号图标逐段点亮（尊重系统动画缩放设置）。
- 状态卡标题改为「功能正常」，标题旁与右上角增加 Wi-Fi + 信号柱 + 4G/5G 图标组。
- 主页 TikTok 只保留覆盖国家选择，开/关移至卡页面；选国家后已开启的卡自动按新国家重新应用。
- 卡页签直接显示卡名称，并按启用的卡自动显示（只启用一张只显示一个卡页签）。
- 「不连接基站」解释改为「强制使用 Wi-Fi Calling，避免消耗漫游套餐」。
- 网络验证修复升级为服务器预设选择（默认/Google CN/Google/Cloudflare/GrapheneOS/小米/华为/vivo/三星中国）+ 204 延迟测速，思路来自 pixel-ims-apn-tuner v1.2.3（MIT），自有实现。纳入自动启用与恢复原厂。

## 0.1.30 — 2026-12-23

- 移除「隐藏 VPN 钥匙图标」开关：Android 17 起状态栏新管线不再响应 icon_blacklist，该开关在新系统上无效。

## 0.1.29 — 2026-12-23

- 新增「隐藏 VPN 钥匙图标」开关（网络与显示卡）：经 icon_blacklist 隐藏状态栏钥匙图标，保留其他已隐藏图标，纳入自动启用与恢复原厂。

## 0.1.28

- 主题选择：副标题下主题胶囊，底部网格面板切换莫奈取色/粉蓝白瓷（默认）/珊瑚暖瓷/薄荷青/雾紫/深海蓝；粉蓝白瓷为超淡粉底、白瓷卡片、选项行加深粉、开关开启淡蓝/关闭瓷白灰，易于区分。

## 0.1.27

- 莫奈取色：强调色/底色/卡片色取自系统壁纸调色板（Android 12+）；开关轨道加深与行底色区分；状态栏图标按深浅模式可见；生效功能显示短名（VoLTE 等）而非原始 id。

## 0.1.26

- 界面细化：高 DPI 屏幕加大边距防过宽；Shizuku 状态缩为标题旁小徽章（仅主页，点按激活）；启用已选/恢复原厂并排；主页横幅显示双卡全部生效功能；开关行改为浅色圆角矩形底；选项卡切换平移过渡动画。

## 0.1.25

- 界面重新设计：暖瓷白仪表盘风格（大圆角卡片、珊瑚红强调、胶囊选项卡），与上游界面区分。
- TikTok 覆盖国家码可选（台/美/日/韩/港/新/英/德/法/澳/加/印），默认台湾，选择后立即重新应用。
- 自动更新：启动时检查 GitHub Releases，有新版弹窗下载；可关闭或手动检查。

## 0.1.24 — 2026-12-22

- Fix release build: suppress MissingPermission lint on network
  scan / forbidden-PLMN calls (permission comes from adopted
  shell identity at runtime). Includes 0.1.23 overlap lock.

## 0.1.23 — 2026-12-22

- Base-station block: intersect scanned local networks with the
  SIM forbidden list (FPLMN); on overlap, lock that local network
  directly (with verification). Trial of other networks only
  happens when there is no overlap.

## 0.1.22 — 2026-12-22

- Network scan now uses requestNetworkScan (Settings-style);
  getCellNetworkScanResults does not exist on Android 18 beta.
  Scanned PLMNs on the SIM forbidden list are tried first;
  cell-info PLMNs are the fallback candidate source.

## 0.1.21 — 2026-12-22

- Cached rejected PLMN must match the local MCC or it is
  discarded and rescanned (foreign 313100 looked locked, then
  reverted to automatic). Candidate observation extended to
  ~90s. Success log now actually includes scan details.

## 0.1.20 — 2026-12-22

- Base-station block correctness: candidates come only from the
  real network scan (no SIM forbidden-list fallback, which locked
  foreign PLMN 313100); each candidate is observed for ~26s and
  counts as rejected only if manual mode persists with the SIM
  uncamped. Network block always runs in the broker (stale shell
  direct path removed). Success log includes scan details.

## 0.1.19 — 2026-12-22

- Base-station block redesigned per SIM: scan available networks
  (Settings list), try them one by one (forbidden-marked first),
  lock the first rejected one, and save it keyed by SIM ICCID so
  later enables lock instantly; a different SIM rescans. Log
  warns the scan can take minutes. Disable restores automatic.
- Home iwlan switch renamed to "Keep iwlan out of Google VPN".
- TikTok fix now overrides SIM country ISO to Taiwan (tw).

## 0.1.18 — 2026-12-22

- Base-station block now prefers a network that exists locally
  but is on the SIM forbidden list (present in cell info and
  forbidden, e.g. China Broadnet): registration is rejected and
  manual mode persists. Nonexistent-PLMN selection failed and
  reverted to automatic on device.

## 0.1.17 — 2026-12-22

- Base-station block now prefers a nonexistent local PLMN
  (high MNC, absent from cell info) over forbidden-list entries:
  this SIM can register on local networks, so a forbidden local
  entry still camped (China Unicom). Registration on a
  nonexistent PLMN fails and stays manually locked; selection is
  retried once if it reverts to automatic.

## 0.1.16 — 2026-12-22

- Base-station block locality now comes from every active
  subscription's cell info / serving operator, not only the
  blocked SIM (which is not camped, so its cell info is empty and
  selection fell back to a foreign forbidden PLMN whose manual
  selection failed and reverted to automatic).

## 0.1.15 — 2026-12-21

- Broker instrumentation calls are now serialized: concurrent
  calls (status refresh + user operation) collided and hung until
  the 60s timeout, which is why base-station block kept failing.
- Direct network-block NPE (shell process has no
  TelephonyServiceRegisterer) falls back to the broker.

## 0.1.14 — 2026-12-21

- Activity log moved to its own bottom tab (Home / SIM 1 / SIM 2 /
  Log); entries append with timestamps and are never cleared by
  operations. Manual clear button in the log tab.

## 0.1.13 — 2026-12-21

- Base-station block now executes directly in the Shizuku shell
  service (which already carries MODIFY_PHONE_STATE) instead of
  the instrumentation broker, which kept timing out after 60s on
  Android 18 beta. Broker remains a fallback on SecurityException.
- Network-block state is also read directly first.

## 0.1.12 — 2026-12-21

- Base-station block now prefers a forbidden PLMN in the local MCC
  (rejected fast by the modem) instead of the first SIM forbidden
  entry, which could be a foreign PLMN the modem searches for
  until timeout.
- Network selection calls wait at most 15s in the broker and report
  pending instead of timing out after 60s.
- The base-station block switch is always shown for the non-data
  SIM instead of disappearing while state loads.

## 0.1.11 — 2026-12-21

- Broker worker now runs on a HandlerThread with a Looper and
  finishes instrumentation on the main thread, fixing the
  0.1.10 crash.

## 0.1.10 — 2026-12-21

- Broker instrumentation now runs on a worker thread instead of the
  app main thread: manual network selection blocked the UI until
  ANR killed it, so base-station block on/off both failed.
- Longer broker timeout (60s) for network selection; status redraw
  no longer resets switches while an operation is running.

## 0.1.9 — 2026-12-21

- Auto-apply now runs only on the first app open after a reboot
  (boot-count gated), not on every app launch.
- Enable selected / auto-apply detect options already in effect
  from status and skip rewriting them.
- Status reads never block on broker calls: Wi-Fi Calling and
  base-station-block state are cached and refreshed in the
  background, fixing the stuck "connecting to Shizuku" / home screen.

## 0.1.8 — 2026-12-21

- Faster settings: IMS features for a SIM are written in one batch
  override/broker call instead of one per feature; both SIMs apply
  in parallel during Enable selected / auto-apply; per-SIM status
  state is prefetched in parallel.

## 0.1.7 — 2026-12-21

- Fix app freeze when enabling base-station block: the blocking
  radio scan is removed (present PLMNs come from cached cell info),
  broker calls have a 25s timeout, and status refresh runs on its
  own thread so a slow operation cannot wedge the UI.

## 0.1.6 — 2026-12-21

- Base-station block scan fix: the available-networks entry points
  used before do not exist on current builds. Now reads the SIM
  forbidden-PLMN list (`getForbiddenPlmns`) first, then falls back
  to `getCellNetworkScanResults`.

## 0.1.5 — 2026-12-21

- Enable selected no longer factory-restores first; it only writes
  the currently selected settings (force), so calling toggles are
  never closed by it.
- Base-station block: network scan tries TelephonyManager and
  ITelephony entry points and logs scan diagnostics; if no network
  is marked forbidden, it locks onto a local PLMN absent from the
  scan (not the home PLMN), which the SIM also cannot register on.

## 0.1.3 — 2026-12-21

- Fix IMS feature switches on builds with the CVE-2025-48617 patch
  (e.g. Android 18 beta): `overrideConfig` is blocked for the shell
  uid, so writes now fall back to an instrumentation broker that runs
  under the app uid with the adopted shell permission identity.
  Overrides are session-only on such builds and may need re-applying
  after reboot (auto-apply covers this when the app opens).
- Wi-Fi Calling switch read/write uses the same broker when direct
  ImsMmTelManager access throws in the shell process.
- New per-SIM "Do not connect to base station" switch for the
  calling SIM: scans available networks, auto-detects a forbidden
  PLMN for that SIM and locks onto it so the SIM never camps on
  a roaming network and calls must use cross-SIM / Wi-Fi Calling;
  turning it off restores automatic network selection. Included in
  auto-apply, Enable selected and factory restore.
- Enable selected / Restore factory settings abort before touching
  calling toggles if the IMS override reset fails, cannot run twice
  at once, and identical log lines are collapsed.

## 0.1.2 — 2026-12-21

- Bottom tab bar: Home / SIM 1 / SIM 2. Home holds Enable selected,
  Restore factory settings, TikTok network fix (data SIM), iwlan VPN
  exclusion, network-validation fix, and the VPN card; each SIM tab
  holds that SIM's calling and IMS switches. The old one-tap fix and
  re-register buttons are gone.
- Auto-apply: optionally re-apply the last modified settings when the
  app opens, plus an "apply last settings now" button. Every switch
  change is recorded as the last-settings snapshot.
- Enable selected restores every managed setting to factory and then
  re-applies the currently selected settings; Restore factory
  settings clears them all (with confirmation) and turns auto-apply
  off.
- Plain-language explanations under every English-named IMS feature
  (e.g. USSD over IMS), and the active-features line is now green.
- Removed the raw red error row shown when a SIM's Wi-Fi Calling
  settings cannot be read (data SIM on current builds).

## 0.1.1 — 2026-12-21

- New launcher icon: deep-space backdrop with an aurora orbit ring,
  handset, and orbit node, as an adaptive icon with a monochrome
  (themed icon) layer. Replaces the stock Android call drawable.

## 0.1.0 — 2026-12-21

First release of Pixel IMS Next.

- Cross-SIM backup calling fix: one-tap enable of hidden Backup calling,
  iwlan exclusion from VPN by Google, IMS re-registration, with read-back
  verification.
- Wi-Fi Calling and roaming Wi-Fi Calling switches for the non-data SIM,
  plus region-rejection diagnosis (carrier allowance, serving MCC+MNC,
  roaming state).
- Per-SIM carrier IMS feature switches: VoLTE, VoWiFi, VoNR, ViLTE, UT,
  USSD over IMS, cross-SIM availability, roaming Wi-Fi Calling default,
  5G NSA/SA, NR signal bars, LTE+ icon, APN editing unlock, one-tap reset
  to carrier defaults.
- TikTok network fix for mainland-China SIMs and captive-portal
  network-validation fix.
- Shizuku four-state activation (no root), aurora-glass light/dark UI.
- Upstream attribution in README and NOTICE.md; upstream versions pinned
  in `docs/upstreams.json` with a sync script.

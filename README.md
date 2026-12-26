# Pixel IMS Next

[![Release](https://img.shields.io/github/v/release/xin0aini/Pixel-IMS-Next)](https://github.com/xin0aini/Pixel-IMS-Next/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

VoLTE / VoWiFi / VoNR / ViLTE, cross-SIM backup calling and per-SIM carrier
IMS switches for Google Pixel phones — via Shizuku, no root.
The app interface supports **English and Simplified Chinese**
(switchable in-app); screenshots below are in English.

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

[中文说明](README.zh-CN.md)

Keywords: Pixel VoLTE VoWiFi Wi-Fi Calling VoNR ViLTE cross-SIM backup
calling Shizuku carrier config Pixel 10 Android 18 TikTok fix no root

## Features

### Cross-SIM backup calling & Wi-Fi Calling
- One-tap enable of backup calling (cross-SIM) so a SIM without local
  coverage can place Wi-Fi calls over the other SIM's mobile data.
- Wi-Fi Calling and roaming Wi-Fi Calling switches per SIM, with
  read-back verification after every change.
- Keep iwlan out of Google VPN, so IMS traffic is not captured by the VPN.
- Region diagnosis: when a carrier rejects Wi-Fi calls by location
  (for example AT&T in mainland China), the app says so plainly. No app
  can override a carrier-side geoblock.

### Per-SIM carrier IMS switches
VoLTE, VoWiFi, VoNR, ViLTE, UT, Cross-SIM, roaming WFC, USSD over IMS,
5G NSA/SA, NR signal bars, LTE+, APN editing unlock — each with a plain
explanation, applied in one batch per SIM and verified by read-back.
Works on Android 18 beta, where shell-identity `overrideConfig` is
blocked (CVE-2025-48617), via an instrumentation broker; overrides are
session-only there, so auto-apply re-applies your last settings on the
first app open after a reboot.

### Base-station block （不连接基站）
For a roaming SIM that should never camp on a local base station:
the app scans local networks, intersects them with the SIM's own
forbidden list (FPLMN), locks manual selection onto the overlapping
rejected network, verifies for ~90 seconds that it neither camps nor
reverts to automatic, and saves the result per SIM for instant locking
next time. Turning it off restores automatic network selection.
Detection is per SIM — nothing is hardcoded.

### Network fixes
- **TikTok network fix**: overrides the SIM country ISO apps read
  (selectable country, default Taiwan `tw`) for mainland-China SIMs.
  Does not change modem MCC/MNC.
- **Network validation fix**: captive-portal server presets
  (Google CN / Google / Cloudflare / GrapheneOS / Xiaomi / Huawei /
  vivo / Samsung CN) with read-back verification and a built-in
  latency test — results shown per server, color-coded fastest to
  slowest, so you can pick the quickest reachable endpoint.
- **Carrier profile database**: 1,705 built-in carrier profiles from
  public AOSP data; each SIM page auto-matches its carrier and shows
  capability tags and APNs. Display
  only for now — nothing is written.

### Interface
Jetpack Compose animated interface: splash animation, elastic
buttons and switches, pill bottom-sheet pickers, and a floating tab
bar whose SIM tabs show each enabled card's carrier name (tabs appear
and disappear with the enabled cards). Status dashboard with both
SIMs' active features, Shizuku / theme / language pills, append-only
timestamped activity log, six themes (Pink & Blue Porcelain by
default, Monet dynamic color, Coral Porcelain, Mint, Lavender, Ocean
Blue) with light/dark mode, in-app update check against GitHub
Releases, and English / Simplified Chinese interface. Switches stay
on while a change is applying and only bounce back if it fails.

## Install

**Supported devices:** the Pixel 10 series, running Android 17
(stable) through the latest Android 18 beta.

Download the signed APK from
[Releases](https://github.com/xin0aini/Pixel-IMS-Next/releases),
install [Shizuku](https://github.com/HSSkyBoy/Shizuku) (this maintained
fork is recommended — the official build lags behind and often fails
to open on Android 17+), start it, and grant
Pixel IMS Next access. No root required.

> Do not use other CarrierConfig-writing apps (pixel-ims-apn-tuner,
> carrier-ims-for-pixel, Pixel IMS) at the same time: CarrierConfig
> overrides replace rather than merge, so concurrent writers overwrite
> each other.

## Upstream ideas & attribution

This project merges feature ideas from three upstream projects.
**No upstream source code was copied**; everything is reimplemented
here. Full notices are in [NOTICE.md](NOTICE.md), and pinned upstream
versions are tracked in [docs/upstreams.json](docs/upstreams.json).

- **Backup-Calling-Fixer-for-Pixel** by Kangwei Zhu (MIT) —
  https://github.com/KangweiZhu/Backup-Calling-Fixer-for-Pixel
  Original cross-SIM / iwlan VPN-exclusion implementation this project
  is based on.
- **pixel-ims-apn-tuner** by 4plashy-disprized (MIT) —
  https://github.com/4plashy-disprized/pixel-ims-apn-tuner
  IMS feature-matrix reference. Its carrier APN database (extracted from
  vendor firmware) is **not** included; this app's built-in carrier
  database is generated from public AOSP data instead
  (apns-full-conf.xml + CarrierConfig + MCC table, Apache-2.0), with a
  GSMA TS.32 generic fallback profile and vendor-neutral User-Agent /
  EVS templates.
- **carrier-ims-for-pixel** by ryfineZ (Apache License 2.0) —
  https://github.com/ryfineZ/carrier-ims-for-pixel
  TikTok-fix and captive-portal-fix feature ideas, reimplemented from
  scratch; no Apache-2.0 code is included.
- Instrumentation-broker technique for the CVE-2025-48617
  `overrideConfig` restriction, as popularized by Pixel IMS
  (kyujin-cho/pixel-volte-patch); original implementation here.
- UI design guidance: ui-ux-pro-max-skill and apple-design-skill
  (both MIT; design reference only, no code included).

Shizuku is used at runtime for privilege activation and is not bundled.

## License

[MIT License](LICENSE). Anyone may use, copy, modify, merge, publish
and distribute this software, including commercially, provided the
copyright and license notices are kept. The software is provided
"as is", without warranty. Original copyright © Kangwei Zhu is
retained; new code © xin0aini.

Pixel IMS Next is an unofficial community project, not affiliated
with or endorsed by Google. "Pixel" is a trademark of Google LLC.

# Notices

**Pixel IMS Next** (`io.github.xin0aini.pixelimsnext`) is an unofficial
community project. It is not affiliated with or endorsed by Google.
"Pixel" is a trademark of Google LLC.

This project is MIT-licensed (see LICENSE; the original copyright notice
of Kangwei Zhu is retained). It is based on, and merges feature ideas from,
the following upstream projects:

- **Backup-Calling-Fixer-for-Pixel** by Kangwei Zhu (MIT) —
  https://github.com/KangweiZhu/Backup-Calling-Fixer-for-Pixel
  Original cross-SIM / iwlan VPN-exclusion implementation this project is
  based on. The application package was renamed from the upstream
  `io.github.kangweizhu.backupcallingfixer` to
  `io.github.xin0aini.pixelimsnext`; the two cannot upgrade in place.
- **pixel-ims-apn-tuner** by 4plashy-disprized (MIT) —
  https://github.com/4plashy-disprized/pixel-ims-apn-tuner
  IMS/APN feature matrix (VoLTE/VoWiFi/VoNR/ViLTE/UT/USSD/5G) used as a
  feature reference. No source code was copied; the feature catalog in
  `ImsFeatures.java` is original code against public Android CarrierConfig
  keys. The IMS PDN failure-layer diagnosis (IWLAN/IKEv2 vs SIP/IMS vs
  cellular) follows an idea from its v1.2.5 release, reimplemented from
  scratch in `WfcDiagnosis.java`. Its carrier APN database (extracted
  from vendor firmware) is
  **not** included; the built-in carrier database below is generated from
  public AOSP data instead.
- **carrier-ims-for-pixel** by ryfineZ (Apache License 2.0) —
  https://github.com/ryfineZ/carrier-ims-for-pixel
  TikTok network-fix and captive-portal-fix feature ideas. No Apache-2.0
  source code was copied; both are reimplemented from scratch in this
  repository. If Apache-2.0 code is ever vendored in the future, its
  license text and copyright notices must be retained in the vendored
  directory per Apache-2.0 section 4.
- **UI design references** (design guidance only, no code included):
  ui-ux-pro-max-skill (MIT) —
  https://github.com/nextlevelbuilder/ui-ux-pro-max-skill and
  apple-design-skill (MIT) — https://github.com/dickwu/apple-design-skill

- **Instrumentation-broker technique** for the CVE-2025-48617
  `overrideConfig` shell restriction, as popularized by Pixel IMS
  (kyujin-cho/pixel-volte-patch). `BrokerInstrumentation.java` is an
  original implementation of that mechanism; no source code was copied.

Shizuku (https://github.com/HSSkyBoy/Shizuku) is used at runtime for privilege
activation and is not bundled with this project.

- **Built-in carrier database** (`assets/carrier_db.json.gz`): generated
  from Android Open Source Project data — `apns-full-conf.xml`
  (device/sample), CarrierConfig assets (packages/apps/CarrierConfig) and
  the MCC table (frameworks/opt/telephony) — all Apache License 2.0,
  Copyright The Android Open Source Project. The generic fallback profile
  follows GSMA TS.32 concepts; User-Agent / EVS templates are
  vendor-neutral originals. No vendor firmware data is included.

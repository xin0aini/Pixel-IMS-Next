package io.github.xin0aini.pixelimsnext;

import android.content.Context;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.telephony.SubscriptionInfo;
import android.telephony.TelephonyManager;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shizuku user service. Runs as the shell uid, which holds MODIFY_PHONE_STATE and
 * READ_PRIVILEGED_PHONE_STATE, and talks to hidden system services through reflection.
 */
public class PrivService extends IPrivService.Stub {

    static final String IWLAN = "com.google.android.iwlan";
    static final String VPN_BY_GOOGLE = "com.google.android.apps.privacy.wildlife";
    static final int MOBILE_DATA_POLICY_AUTO_DATA_SWITCH = 3;
    static final String CALLING_PACKAGE = "com.android.shell";
    /** ImsMmTelManager.WIFI_MODE_WIFI_PREFERRED. */
    static final int WIFI_MODE_WIFI_PREFERRED = 2;

    private static Context cachedContext;

    /**
     * Desired CarrierConfig feature state per subscription. overrideConfig replaces the
     * previous override bundle, so every toggle reapplies the complete desired state.
     */
    private static final Map<Integer, Map<String, Boolean>> desiredFeatures = new HashMap<>();
    /** Carrier-data completion extras per subscription, merged into every override bundle. */
    private static final Map<Integer, JSONObject> fillExtras = new HashMap<>();
    private static volatile String tiktokCountry = "tw";

    public PrivService() {
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    // ---- reflection helpers ----

    private static Object service(String name, String itf) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, name);
        return Class.forName(itf + "$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Object telephony() throws Exception {
        return service("phone", "com.android.internal.telephony.ITelephony");
    }

    private static Object isub() throws Exception {
        return service("isub", "com.android.internal.telephony.ISub");
    }

    private static Object call(Object target, String method, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(method + "/" + args.length);
    }

    /** Calls a method whose exact signature varies across releases, filling arguments by type. */
    private static Object callFilled(Object target, String method) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (!m.getName().equals(method)) continue;
            Class<?>[] pt = m.getParameterTypes();
            Object[] args = new Object[pt.length];
            boolean firstString = true;
            for (int i = 0; i < pt.length; i++) {
                if (pt[i] == String.class) {
                    args[i] = firstString ? CALLING_PACKAGE : null;
                    firstString = false;
                } else if (pt[i] == boolean.class) {
                    args[i] = true;
                } else if (pt[i] == int.class) {
                    args[i] = 0;
                }
            }
            return m.invoke(target, args);
        }
        throw new NoSuchMethodException(method);
    }

    private static String exec(String cmd) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Exception e) {
            return "exec failed: " + e;
        }
    }

    /** exec with a hard timeout so a wedged broker cannot hang the service. */
    private static String execTimeout(String cmd, int seconds) {
        try {
            Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (sb) {
                            sb.append(line).append('\n');
                        }
                    }
                } catch (Exception ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "broker timeout after " + seconds + "s";
            }
            reader.join(1000);
            synchronized (sb) {
                return sb.toString();
            }
        } catch (Exception e) {
            return "exec failed: " + e;
        }
    }

    private static String err(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private int defaultDataSub() throws Exception {
        return (Integer) call(isub(), "getDefaultDataSubId");
    }

    private int[] activeSubs() throws Exception {
        return (int[]) call(isub(), "getActiveSubIdList", false);
    }

    /**
     * The Shizuku user service process has no Activity, but it is still an app process, so
     * ActivityThread can hand us its Application context. Needed for ImsMmTelManager and
     * TelephonyManager, which are Context system services rather than raw binders.
     */
    private static Context context() throws Exception {
        if (cachedContext == null) {
            cachedContext = (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        }
        if (cachedContext == null) throw new IllegalStateException("no application context");
        return cachedContext;
    }

    /** ImsMmTelManager for a subscription, via reflection to stay off hidden-API lists. */
    private static Object mmTel(int subId) throws Exception {
        Object imsManager = context().getSystemService(
                Class.forName("android.telephony.ims.ImsManager"));
        if (imsManager == null) throw new IllegalStateException("no ImsManager");
        return call(imsManager, "getImsMmTelManager", subId);
    }

    // ---- instrumentation broker (CVE-2025-48617 shell restriction workaround) ----

    /**
     * Runs BrokerInstrumentation under this app's own uid via shell. The broker adopts
     * the shell permission identity, so overrideConfig / VoWiFi setters work even though
     * direct calls from this shell process are rejected. Returns the result bundle as
     * JSON (ok / verified / wfcEnabled / wfcRoamingEnabled / error).
     */
    private static final Object BROKER_LOCK = new Object();

    private static JSONObject brokerCall(String... keyValues) {
        // Only one instrumentation of this app can run at a time; concurrent
        // broker calls (status refresh + user operation) collide and hang
        // until timeout. Serialize them.
        synchronized (BROKER_LOCK) {
            return brokerCallLocked(keyValues);
        }
    }

    private static JSONObject brokerCallLocked(String... keyValues) {
        StringBuilder cmd = new StringBuilder("am instrument -w --no-restart");
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            String value = keyValues[i + 1];
            if (!value.matches("[A-Za-z0-9_+\\-/=]+")) {
                throw new IllegalArgumentException("bad broker arg " + keyValues[i]);
            }
            cmd.append(" -e ").append(keyValues[i]).append(' ').append(value);
        }
        cmd.append(' ').append(BuildConfig.APPLICATION_ID).append("/.BrokerInstrumentation");
        int timeout = 25;
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            if ("op".equals(keyValues[i]) && "netBlockSet".equals(keyValues[i + 1])) timeout = 900;
        }
        String out = execTimeout(cmd.toString(), timeout);
        JSONObject result = new JSONObject();
        try {
            for (String line : out.split("\n")) {
                String prefix = "INSTRUMENTATION_RESULT: ";
                if (!line.startsWith(prefix)) continue;
                String kv = line.substring(prefix.length());
                int eq = kv.indexOf('=');
                if (eq > 0) result.put(kv.substring(0, eq), kv.substring(eq + 1).trim());
            }
            if (!result.has("ok")) {
                result.put("ok", "false");
                String tail = out.trim();
                if (tail.length() > 300) tail = tail.substring(tail.length() - 300);
                result.put("error", "broker failed: " + tail.replace('\n', ' '));
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    private static boolean brokerOk(JSONObject result) {
        return "true".equals(result.optString("ok"));
    }

    private static String encodeDesired(int subId, Map<String, Boolean> desired) throws Exception {
        JSONObject obj = new JSONObject();
        for (Map.Entry<String, Boolean> e : desired.entrySet()) {
            obj.put(e.getKey(), e.getValue());
        }
        obj.put("_tiktokCountry", tiktokCountry);
        JSONObject fill = fillExtras.get(subId);
        if (fill != null && fill.length() > 0) obj.put("_fill", fill);
        return Base64.encodeToString(obj.toString().getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP);
    }

    // ---- status ----

    @Override
    public String getStatus() {
        JSONObject s = new JSONObject();
        try {
            Object tel = telephony();
            int dds = defaultDataSub();
            s.put("defaultDataSub", dds);

            JSONObject names = new JSONObject();
            java.util.Map<Integer, SubscriptionInfo> infosBySub = new java.util.HashMap<>();
            try {
                @SuppressWarnings("unchecked")
                List<SubscriptionInfo> infos =
                        (List<SubscriptionInfo>) callFilled(isub(), "getActiveSubscriptionInfoList");
                if (infos != null) {
                    for (SubscriptionInfo info : infos) {
                        names.put(String.valueOf(info.getSubscriptionId()),
                                info.getDisplayName() + "|" + info.getSimSlotIndex());
                        infosBySub.put(info.getSubscriptionId(), info);
                    }
                }
            } catch (Throwable t) {
                s.put("namesError", err(t));
            }

            JSONObject iwlan = parseIwlan(exec("dumpsys activity service " + IWLAN));
            Object carrierConfig = null;
            try {
                carrierConfig = service("carrier_config",
                        "com.android.internal.telephony.ICarrierConfigLoader");
            } catch (Throwable ignored) {
            }

            JSONArray subs = new JSONArray();
            for (int sub : activeSubs()) {
                JSONObject o = new JSONObject();
                o.put("subId", sub);
                String nameSlot = names.optString(String.valueOf(sub), "?|?");
                o.put("name", nameSlot.substring(0, nameSlot.lastIndexOf('|')));
                o.put("slot", nameSlot.substring(nameSlot.lastIndexOf('|') + 1));
                o.put("isDefaultData", sub == dds);
                try {
                    o.put("autoDataSwitch", (Boolean) call(tel, "isMobileDataPolicyEnabled",
                            sub, MOBILE_DATA_POLICY_AUTO_DATA_SWITCH));
                    o.put("crossSim", (Boolean) call(tel, "isCrossSimCallingEnabledByUser", sub));
                    o.put("imsRegistered", (Boolean) call(tel, "isImsRegistered", sub));
                    o.put("imsTech", (Integer) call(tel, "getImsRegTechnologyForMmTel", sub));
                } catch (Throwable t) {
                    o.put("error", err(t));
                }
                if (carrierConfig != null) {
                    try {
                        PersistableBundle b = (PersistableBundle) call(carrierConfig,
                                "getConfigForSubIdWithFeature", sub, CALLING_PACKAGE, null);
                        o.put("crossSimAvailable",
                                b.getBoolean("carrier_cross_sim_ims_available_bool"));
                        o.put("wfcAvailable",
                                b.getBoolean("carrier_wfc_ims_available_bool"));
                        o.put("wfcRoamingDefault",
                                b.getBoolean("carrier_default_wfc_ims_roaming_enabled_bool"));
                        o.put("editableWfcMode",
                                b.getBoolean("editable_wfc_mode_bool"));
                        o.put("editableWfcRoamingMode",
                                b.getBoolean("editable_wfc_roaming_mode_bool"));
                        JSONObject feats = new JSONObject();
                        for (ImsFeatures.Feature f : ImsFeatures.ALL) {
                            feats.put(f.id, f.isOn(b));
                        }
                        o.put("features", feats);
                        o.put("effectiveFeatures", ImsFeatures.effectiveSummary(b));
                    } catch (Throwable ignored) {
                    }
                }
                // Carrier-completion inputs: existing APNs for this SIM's
                // MCC/MNC and current values of completable CarrierConfig keys.
                try {
                    SubscriptionInfo inf0 = infosBySub.get(sub);
                    if (inf0 != null) {
                        o.put("apns", queryApns(inf0.getMccString(), inf0.getMncString()));
                    }
                } catch (Throwable ignored) {
                }
                if (carrierConfig != null) {
                    try {
                        PersistableBundle b = (PersistableBundle) call(carrierConfig,
                                "getConfigForSubIdWithFeature", sub, CALLING_PACKAGE, null);
                        JSONObject ccv = new JSONObject();
                        ccv.put("default_mtu_int", b.getInt("default_mtu_int"));
                        ccv.put("ims_user_agent_string",
                                b.getString("ims_user_agent_string", ""));
                        ccv.put("sip_timer_t1_millis_int",
                                b.getInt("sip_timer_t1_millis_int"));
                        ccv.put("sip_timer_t2_millis_int",
                                b.getInt("sip_timer_t2_millis_int"));
                        o.put("ccValues", ccv);
                    } catch (Throwable ignored) {
                    }
                }
                SubscriptionInfo info = infosBySub.get(sub);
                if (info != null) {
                    o.put("homeMcc", info.getMccString());
                    o.put("homeMnc", info.getMncString());
                    o.put("carrierName", String.valueOf(info.getCarrierName()));
                    // ICCID prefix only: enough for MVNO iccid rules, never the
                    // full identifier.
                    try {
                        String icc = info.getIccId();
                        if (icc != null && icc.length() > 7) {
                            o.put("iccidPrefix", icc.substring(0, Math.min(10, icc.length())));
                        }
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    TelephonyManager tm = context()
                            .getSystemService(TelephonyManager.class)
                            .createForSubscriptionId(sub);
                    o.put("servingOperator", tm.getNetworkOperator());
                    o.put("networkRoaming", tm.isNetworkRoaming());
                    // Carrier-profile matching inputs (display only). IMSI is
                    // truncated to a prefix for MVNO imsi rules.
                    try { o.put("spn", tm.getSimOperatorName()); } catch (Throwable ignored) { }
                    try { o.put("gid1", tm.getGroupIdLevel1()); } catch (Throwable ignored) { }
                    try {
                        String imsi = tm.getSubscriberId();
                        if (imsi != null && imsi.length() > 5) {
                            o.put("imsiPrefix", imsi.substring(0, Math.min(10, imsi.length())));
                        }
                    } catch (Throwable ignored) { }
                    try { o.put("carrierId", tm.getSimCarrierId()); } catch (Throwable ignored) { }
                    try { o.put("simCountryIso", tm.getSimCountryIso()); } catch (Throwable ignored) { }
                } catch (Throwable t) {
                    o.put("servingError", err(t));
                }
                JSONObject net = networkBlockState(sub);
                if (net != null) {
                    try {
                        o.put("networkBlocked", net.optBoolean("networkBlocked"));
                        o.put("manualPlmn", net.optString("manualPlmn"));
                    } catch (Exception ignored) {
                    }
                }
                JSONObject wfc = wfcState(sub);
                if (wfc != null) {
                    try {
                        o.put("wfcEnabled", wfc.optBoolean("wfcEnabled"));
                        o.put("wfcRoamingEnabled", wfc.optBoolean("wfcRoamingEnabled"));
                    } catch (Exception ignored) {
                    }
                }
                JSONObject iw = iwlan.optJSONObject(String.valueOf(sub));
                if (iw != null) o.put("iwlan", iw);
                subs.put(o);
            }
            s.put("subs", subs);

            String conn = exec("dumpsys connectivity");
            Matcher m = Pattern.compile("Active default network: (\\S+)").matcher(conn);
            if (m.find()) s.put("defaultNetwork", m.group(1));
            s.put("vpns", parseVpns(conn));
            String captiveUrl = exec("settings get global captive_portal_https_url");
            s.put("captivePortalPreset", CaptivePresets.idForHost(captiveUrl));
            s.put("captivePortalFix", !captiveUrl.contains("null")
                    && !captiveUrl.trim().isEmpty());

            try {
                List<String> excluded = exclusionList();
                s.put("vpnByGoogleExcludesIwlan", excluded.contains(IWLAN));
                s.put("exclusionList", new JSONArray(excluded));
            } catch (Throwable t) {
                s.put("vpnExclusionError", err(t));
            }
        } catch (Throwable t) {
            try {
                s.put("error", err(t));
            } catch (Exception ignored) {
            }
        }
        return s.toString();
    }

    private static final Map<Integer, JSONObject> wfcCache = new HashMap<>();
    private static final Map<Integer, Long> wfcCacheAt = new HashMap<>();

    /**
     * Wi-Fi Calling switch state for a SIM. Direct ImsMmTelManager access from this
     * shell process throws on current builds (TelephonyServiceManager NPE), so fall
     * back to the instrumentation broker. Cached briefly because status polls often.
     */
    private static final java.util.Set<Integer> wfcRefreshing =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * Cached Wi-Fi Calling state; never blocks status on a broker call. On a
     * cache miss/stale entry, refreshes in the background and returns the last
     * known value (or null on first ever read, switches appear next poll).
     */
    private JSONObject wfcState(int subId) {
        long now = System.currentTimeMillis();
        Long at = wfcCacheAt.get(subId);
        boolean fresh = at != null && now - at < 30000 && wfcCache.containsKey(subId);
        if (!fresh && wfcRefreshing.add(subId)) {
            new Thread(() -> {
                try {
                    JSONObject state = null;
                    try {
                        Object mm = mmTel(subId);
                        state = new JSONObject();
                        state.put("wfcEnabled",
                                (Boolean) call(mm, "isVoWiFiSettingEnabled"));
                        state.put("wfcRoamingEnabled",
                                (Boolean) call(mm, "isVoWiFiRoamingSettingEnabled"));
                    } catch (Throwable ignored) {
                        JSONObject r = brokerCall("op", "wfcGet", "subId",
                                String.valueOf(subId));
                        if (brokerOk(r)) {
                            state = new JSONObject();
                            state.put("wfcEnabled", Boolean.parseBoolean(
                                    r.optString("wfcEnabled")));
                            state.put("wfcRoamingEnabled", Boolean.parseBoolean(
                                    r.optString("wfcRoamingEnabled")));
                        }
                    }
                    wfcCache.put(subId, state);
                    wfcCacheAt.put(subId, System.currentTimeMillis());
                } catch (Exception ignored) {
                } finally {
                    wfcRefreshing.remove(subId);
                }
            }).start();
        }
        return wfcCache.get(subId);
    }

    private static final Map<Integer, JSONObject> netCache = new HashMap<>();
    private static final Map<Integer, Long> netCacheAt = new HashMap<>();

    /** Manual-selection (base-station block) state, broker-backed like wfcState. */
    private static final java.util.Set<Integer> netRefreshing =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private JSONObject networkBlockState(int subId) {
        long now = System.currentTimeMillis();
        Long at = netCacheAt.get(subId);
        boolean fresh = at != null && now - at < 30000 && netCache.containsKey(subId);
        if (!fresh && netRefreshing.add(subId)) {
            new Thread(() -> {
                try {
                    JSONObject state = null;
                    try {
                        TelephonyManager tm = telephony(subId);
                        state = new JSONObject();
                        state.put("networkBlocked", tm.getNetworkSelectionMode()
                                == TelephonyManager.NETWORK_SELECTION_MODE_MANUAL);
                        String plmn = tm.getManualNetworkSelectionPlmn();
                        state.put("manualPlmn", plmn == null ? "" : plmn);
                    } catch (Throwable directError) {
                        JSONObject r = brokerCall("op", "netGet", "subId",
                                String.valueOf(subId));
                        if (brokerOk(r)) {
                            state = new JSONObject();
                            state.put("networkBlocked", Boolean.parseBoolean(
                                    r.optString("networkBlocked")));
                            state.put("manualPlmn", r.optString("manualPlmn"));
                        }
                    }
                    netCache.put(subId, state);
                    netCacheAt.put(subId, System.currentTimeMillis());
                } catch (Exception ignored) {
                } finally {
                    netRefreshing.remove(subId);
                }
            }).start();
        }
        return netCache.get(subId);
    }

    private static TelephonyManager telephony(int subId) throws Exception {
        return context().getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
    }

    /**
     * Base-station block executed directly in this shell process. The broker
     * instrumentation path kept timing out on network selection (Android 18
     * beta), while shell identity already carries MODIFY_PHONE_STATE.
     */
    private JSONObject directNetworkBlock(int subId, boolean enabled) throws Exception {
        TelephonyManager tm = telephony(subId);
        String plmn = tm.getManualNetworkSelectionPlmn();
        StringBuilder info = new StringBuilder();
        boolean pending;
        if (enabled) {
            java.util.List<String> forbidden = new ArrayList<>();
            try {
                Object f = call(tm, "getForbiddenPlmns");
                if (f instanceof String[]) {
                    for (String x : (String[]) f) {
                        if (x != null && !x.isEmpty()) forbidden.add(x);
                    }
                }
            } catch (Throwable t) {
                info.append("forbiddenPlmns:").append(err(t)).append(' ');
            }
            java.util.Set<String> present = new java.util.HashSet<>();
            java.util.Set<String> localMccs = new java.util.HashSet<>();
            try {
                java.util.List<android.telephony.CellInfo> cells = tm.getAllCellInfo();
                if (cells != null) {
                    for (android.telephony.CellInfo cell : cells) {
                        android.telephony.CellIdentity id = cell.getCellIdentity();
                        if (id == null) continue;
                        String mcc = (String) call(id, "getMccString");
                        String mnc = (String) call(id, "getMncString");
                        if (mcc == null || mnc == null) continue;
                        present.add(mcc + mnc);
                        localMccs.add(mcc);
                    }
                }
            } catch (Throwable t) {
                info.append("cellInfo:").append(err(t)).append(' ');
            }
            info.append("forbidden=").append(forbidden.size())
                    .append(" present=").append(present).append(' ');
            String chosen = null;
            for (String x : forbidden) {
                if (x.length() >= 3 && localMccs.contains(x.substring(0, 3))) {
                    chosen = x;
                    break;
                }
            }
            if (chosen == null && !present.isEmpty()) {
                String home = null;
                try {
                    android.telephony.SubscriptionManager sm =
                            (android.telephony.SubscriptionManager) context()
                                    .getSystemService(
                                            Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                    SubscriptionInfo si = sm.getActiveSubscriptionInfo(subId);
                    if (si != null) home = si.getMccString() + si.getMncString();
                } catch (Throwable ignored) {
                }
                String mcc = localMccs.iterator().next();
                for (int i = 0; i < 100 && chosen == null; i++) {
                    String candidate = mcc + String.format("%02d", i);
                    if (!present.contains(candidate) && !candidate.equals(home)
                            && !forbidden.contains(candidate)) {
                        // Absent local PLMN; also try 3-digit MNC form check
                        // via present set only, 2-digit is enough to lock.
                        chosen = candidate;
                    }
                }
            }
            if (chosen == null && !forbidden.isEmpty()) chosen = forbidden.get(0);
            if (chosen != null) plmn = chosen;
            if (plmn == null || plmn.isEmpty()) {
                throw new IllegalStateException(
                        "no forbidden network found [" + info.toString().trim() + "]");
            }
            String target = plmn;
            pending = runBounded(() -> {
                if (!tm.setNetworkSelectionModeManual(target, true)) {
                    throw new IllegalStateException("manual selection rejected");
                }
            });
        } else {
            pending = runBounded(tm::setNetworkSelectionModeAutomatic);
        }
        Thread.sleep(500);
        boolean blocked = tm.getNetworkSelectionMode()
                == TelephonyManager.NETWORK_SELECTION_MODE_MANUAL;
        JSONObject r = new JSONObject();
        r.put("ok", "true");
        r.put("networkBlocked", String.valueOf(blocked));
        String manual = tm.getManualNetworkSelectionPlmn();
        r.put("manualPlmn", manual == null ? (plmn == null ? "" : plmn) : manual);
        r.put("pending", String.valueOf(pending));
        r.put("verified", String.valueOf(blocked == enabled || pending));
        r.put("scanInfo", info.toString().trim());
        return r;
    }

    private static boolean runBounded(Runnable call) throws Exception {
        final Throwable[] failure = new Throwable[1];
        Thread t = new Thread(() -> {
            try {
                call.run();
            } catch (Throwable e) {
                failure[0] = e;
            }
        });
        t.start();
        t.join(15000);
        if (t.isAlive()) return true;
        if (failure[0] instanceof SecurityException) {
            throw (SecurityException) failure[0];
        }
        if (failure[0] != null) throw new Exception(failure[0]);
        return false;
    }

    @Override
    public String setNetworkBlock(int subId, boolean enabled) {
        JSONObject r;
        try {
            // Always the app-process broker: it scans, tries candidates and
            // caches the rejected PLMN per SIM. The shell direct path used
            // stale selection logic and locked wrong networks.
            r = brokerCall("op", "netBlockSet", "subId", String.valueOf(subId),
                    "enabled", String.valueOf(enabled));
        } catch (Throwable t) {
            r = new JSONObject();
            try {
                r.put("ok", "false");
                r.put("error", err(t));
            } catch (Exception ignored) {
            }
        }
        if (brokerOk(r)) {
            try {
                JSONObject state = new JSONObject();
                state.put("networkBlocked",
                        Boolean.parseBoolean(r.optString("networkBlocked")));
                state.put("manualPlmn", r.optString("manualPlmn"));
                netCache.put(subId, state);
                netCacheAt.put(subId, System.currentTimeMillis());
            } catch (Exception ignored) {
            }
        }
        JSONObject e;
        if (brokerOk(r)) {
            e = event("networkBlock", "subId", subId, "enabled", enabled,
                    "verified", "true".equals(r.optString("verified")),
                    "plmn", r.optString("manualPlmn"),
                    "scanInfo", r.optString("scanInfo"));
        } else {
            e = event("networkBlock", "subId", subId, "enabled", enabled,
                    "error", r.optString("error", "broker failed"),
                    "scanInfo", r.optString("scanInfo"));
        }
        return new JSONArray().put(e).toString();
    }

    private void cacheWfcState(int subId, JSONObject brokerResult) {
        try {
            JSONObject state = new JSONObject();
            state.put("wfcEnabled",
                    Boolean.parseBoolean(brokerResult.optString("wfcEnabled")));
            state.put("wfcRoamingEnabled",
                    Boolean.parseBoolean(brokerResult.optString("wfcRoamingEnabled")));
            wfcCache.put(subId, state);
            wfcCacheAt.put(subId, System.currentTimeMillis());
        } catch (Exception ignored) {
        }
    }

    /** Parses per-slot provider sections of the iwlan data service dump, keyed by subId. */
    private static JSONObject parseIwlan(String dump) {
        JSONObject out = new JSONObject();
        String[] sections = dump.split("---- IwlanDataServiceProvider\\[");
        for (int i = 1; i < sections.length; i++) {
            String sec = sections[i];
            Matcher sub = Pattern.compile("subID: (-?\\d+)").matcher(sec);
            if (!sub.find()) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("networkConnected", sec.contains("isNetworkConnected: true"));
                o.put("epdgConnected", sec.contains("Has ePDG connected for normal session: true"));
                Matcher net = Pattern.compile("mIkeSessionNetwork: (\\S+)").matcher(sec);
                if (net.find()) o.put("ikeNetwork", net.group(1));
                out.put(sub.group(1), o);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Finds VPN networks in dumpsys connectivity and whether their uid ranges cover uid 1000. */
    private static JSONArray parseVpns(String conn) {
        JSONArray out = new JSONArray();
        for (String line : conn.split("\n")) {
            if (!line.contains("NetworkAgentInfo{") || !line.matches(".*Transports: [A-Z|]*VPN.*")) {
                continue;
            }
            try {
                JSONObject o = new JSONObject();
                Matcher owner = Pattern.compile("OwnerUid: (\\d+)").matcher(line);
                if (owner.find()) {
                    String uid = owner.group(1);
                    String pkgs = exec("pm list packages --uid " + uid).trim();
                    Matcher pkg = Pattern.compile("package:(\\S+)").matcher(pkgs);
                    o.put("owner", pkg.find() ? pkg.group(1) : "uid " + uid);
                }
                Matcher uids = Pattern.compile("Uids: <\\{([^}]*)\\}>").matcher(line);
                boolean covers = false;
                if (uids.find()) {
                    for (String range : uids.group(1).split(",")) {
                        String[] ab = range.trim().split("-");
                        if (ab.length != 2) continue;
                        long a = Long.parseLong(ab[0]);
                        long b = Long.parseLong(ab[1]);
                        if (a <= 1000 && 1000 <= b) covers = true;
                    }
                }
                o.put("coversUid1000", covers);
                out.put(o);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    // ---- VPN by Google exclusion list (the same list its "Exclude selected apps" page edits) ----

    private static Object vpnManager() throws Exception {
        return service("vpn_management", "android.net.IVpnManager");
    }

    private static List<String> exclusionList() throws Exception {
        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) call(vpnManager(), "getAppExclusionList", 0, VPN_BY_GOOGLE);
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }

    // ---- actions ----
    //
    // Every action returns a JSON array of events ({"op": ..., ...}). This process has no access
    // to the app's resources, so the app turns the events into localized log lines.

    private static JSONObject event(String op, Object... keyValues) {
        JSONObject e = new JSONObject();
        try {
            e.put("op", op);
            for (int i = 0; i + 1 < keyValues.length; i += 2) {
                e.put((String) keyValues[i], keyValues[i + 1]);
            }
        } catch (Exception ignored) {
        }
        return e;
    }

    private JSONObject autoDataSwitchEvent(int subId, boolean enabled) {
        try {
            call(telephony(), "setMobileDataPolicyEnabled",
                    subId, MOBILE_DATA_POLICY_AUTO_DATA_SWITCH, enabled);
            return event("autoDataSwitch", "subId", subId, "enabled", enabled);
        } catch (Throwable t) {
            return event("autoDataSwitch", "subId", subId, "enabled", enabled, "error", err(t));
        }
    }

    private JSONObject crossSimEvent(int subId, boolean enabled) {
        try {
            call(telephony(), "setCrossSimCallingEnabled", subId, enabled);
            return event("crossSim", "subId", subId, "enabled", enabled);
        } catch (Throwable t) {
            return event("crossSim", "subId", subId, "enabled", enabled, "error", err(t));
        }
    }

    /**
     * Toggles cross-SIM off and on for the non-data SIMs. iwlan re-registers its network callback on
     * that event; without it, a callback registered while a VPN covered uid 1000 keeps tracking the
     * VPN even after uid 1000 is excluded, and cross-SIM stays unregistered until the VPN restarts.
     */
    private JSONObject kickEvent() {
        try {
            Object tel = telephony();
            int dds = defaultDataSub();
            List<Integer> targets = new ArrayList<>();
            for (int sub : activeSubs()) {
                if (sub != dds && (Boolean) call(tel, "isCrossSimCallingEnabledByUser", sub)) {
                    targets.add(sub);
                }
            }
            if (!targets.isEmpty()) {
                for (int sub : targets) call(tel, "setCrossSimCallingEnabled", sub, false);
                Thread.sleep(2000);
                for (int sub : targets) call(tel, "setCrossSimCallingEnabled", sub, true);
            }
            return event("kick", "subs", new JSONArray(targets));
        } catch (Throwable t) {
            return event("kick", "error", err(t));
        }
    }

    private JSONObject carrierListEvent(String packagesCsv) {
        StringBuilder csv = new StringBuilder();
        for (String p : packagesCsv.split("[,\\s]+")) {
            if (p.matches("[A-Za-z0-9_.]+") && !p.equals(IWLAN)) {
                csv.append(p).append(',');
            }
        }
        csv.append(IWLAN);
        String out = exec("am broadcast"
                + " -n com.android.settings/com.google.android.settings.vpn2.AppBypassBroadcastReceiver"
                + " -a com.google.android.settings.action.UPDATE_CARRIER_APP_LIST"
                + " --esal com.google.android.wildlife.extra.CARRIER_APP_LIST " + csv);
        return out.contains("Broadcast completed")
                ? event("carrierList", "packages", csv.toString())
                : event("carrierList", "packages", csv.toString(), "error", out.trim());
    }

    private JSONObject iwlanExcludedEvent(boolean excluded) {
        try {
            List<String> list = exclusionList();
            list.remove(IWLAN);
            if (excluded) list.add(IWLAN);
            boolean ok = (Boolean) call(vpnManager(), "setAppExclusionList", 0, VPN_BY_GOOGLE, list);
            return event("iwlanExcluded", "excluded", excluded, "ok", ok);
        } catch (Throwable t) {
            return event("iwlanExcluded", "excluded", excluded, "error", err(t));
        }
    }

    @Override
    public String setAutoDataSwitch(int subId, boolean enabled) {
        return new JSONArray().put(autoDataSwitchEvent(subId, enabled)).toString();
    }

    @Override
    public String setCrossSim(int subId, boolean enabled) {
        return new JSONArray().put(crossSimEvent(subId, enabled)).toString();
    }

    @Override
    public String kickIwlan() {
        return new JSONArray().put(kickEvent()).toString();
    }

    @Override
    public String injectCarrierList(String packagesCsv) {
        return new JSONArray().put(carrierListEvent(packagesCsv)).toString();
    }

    /** Adds or removes iwlan; after adding, re-registers so iwlan picks up the cellular network. */
    private void putIwlanExcluded(JSONArray events, boolean excluded) {
        events.put(iwlanExcludedEvent(excluded));
        if (!excluded) return;
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ignored) {
        }
        events.put(kickEvent());
    }

    @Override
    public String setIwlanExcluded(boolean excluded) {
        JSONArray events = new JSONArray();
        putIwlanExcluded(events, excluded);
        return events.toString();
    }

    /**
     * Turns Wi-Fi Calling itself on for a SIM, including while roaming, and prefers Wi-Fi
     * (cross-SIM counts as Wi-Fi here) over cellular in both cases. Without the roaming half,
     * a SIM that is camped on a foreign network can register IMS and still have outgoing
     * calls rejected by the carrier with "service not allowed in this location", which the
     * dialer shows as "Wi-Fi calling is not supported in this area".
     */
    private JSONObject wfcEvent(int subId, boolean enabled) {
        try {
            Object mm = mmTel(subId);
            call(mm, "setVoWiFiSettingEnabled", enabled);
            if (enabled) {
                call(mm, "setVoWiFiRoamingSettingEnabled", true);
                call(mm, "setVoWiFiModeSetting", WIFI_MODE_WIFI_PREFERRED);
                call(mm, "setVoWiFiRoamingModeSetting", WIFI_MODE_WIFI_PREFERRED);
            }
            boolean verified = (Boolean) call(mm, "isVoWiFiSettingEnabled") == enabled
                    && (!enabled || (Boolean) call(mm, "isVoWiFiRoamingSettingEnabled"));
            wfcCache.remove(subId);
            return event("wfc", "subId", subId, "enabled", enabled, "verified", verified);
        } catch (Throwable t) {
            JSONObject r = brokerCall("op", "wfcSet", "subId", String.valueOf(subId),
                    "enabled", String.valueOf(enabled));
            if (brokerOk(r)) {
                cacheWfcState(subId, r);
                return event("wfc", "subId", subId, "enabled", enabled,
                        "verified", "true".equals(r.optString("verified")));
            }
            return event("wfc", "subId", subId, "enabled", enabled,
                    "error", r.optString("error", err(t)));
        }
    }

    private JSONObject wfcRoamingEvent(int subId, boolean enabled) {
        try {
            Object mm = mmTel(subId);
            call(mm, "setVoWiFiRoamingSettingEnabled", enabled);
            if (enabled) {
                call(mm, "setVoWiFiRoamingModeSetting", WIFI_MODE_WIFI_PREFERRED);
            }
            boolean verified =
                    (Boolean) call(mm, "isVoWiFiRoamingSettingEnabled") == enabled;
            wfcCache.remove(subId);
            return event("wfcRoaming", "subId", subId, "enabled", enabled,
                    "verified", verified);
        } catch (Throwable t) {
            JSONObject r = brokerCall("op", "wfcRoamingSet", "subId",
                    String.valueOf(subId), "enabled", String.valueOf(enabled));
            if (brokerOk(r)) {
                cacheWfcState(subId, r);
                return event("wfcRoaming", "subId", subId, "enabled", enabled,
                        "verified", "true".equals(r.optString("verified")));
            }
            return event("wfcRoaming", "subId", subId, "enabled", enabled,
                    "error", r.optString("error", err(t)));
        }
    }

    @Override
    public String setWfc(int subId, boolean enabled) {
        JSONArray events = new JSONArray();
        events.put(wfcEvent(subId, enabled));
        if (enabled) events.put(kickEvent());
        return events.toString();
    }

    @Override
    public String setWfcRoaming(int subId, boolean enabled) {
        JSONArray events = new JSONArray();
        events.put(wfcRoamingEvent(subId, enabled));
        if (enabled) events.put(kickEvent());
        return events.toString();
    }

    private static Object carrierConfigLoader() throws Exception {
        return service("carrier_config", "com.android.internal.telephony.ICarrierConfigLoader");
    }

    private PersistableBundle effectiveConfig(int subId) throws Exception {
        return (PersistableBundle) call(carrierConfigLoader(),
                "getConfigForSubIdWithFeature", subId, CALLING_PACKAGE, null);
    }

    /** Feature bundle plus carrier-completion extras (override replaces, so merge always). */
    private static PersistableBundle bundleWithFill(int subId, Map<String, Boolean> desired) {
        PersistableBundle bundle = ImsFeatures.bundleFor(desired, tiktokCountry);
        JSONObject fill = fillExtras.get(subId);
        if (fill != null) {
            java.util.Iterator<String> keys = fill.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject v = fill.optJSONObject(key);
                if (v == null) continue;
                switch (v.optString("t")) {
                    case "i": bundle.putInt(key, v.optInt("v")); break;
                    case "b": bundle.putBoolean(key, v.optBoolean("v")); break;
                    default: bundle.putString(key, v.optString("v")); break;
                }
            }
        }
        return bundle;
    }

    private JSONObject imsFeatureEvent(int subId, String featureId, boolean enabled) {
        // "tiktokFix:us" selects the override country ISO.
        if (featureId.startsWith("tiktokFix:")) {
            tiktokCountry = featureId.substring("tiktokFix:".length());
            featureId = "tiktokFix";
        }
        try {
            ImsFeatures.Feature feature = ImsFeatures.byId(featureId);
            if (feature == null) throw new IllegalArgumentException("unknown feature " + featureId);
            Map<String, Boolean> desired = desiredFeatures.get(subId);
            if (desired == null) {
                desired = new HashMap<>();
                PersistableBundle current = effectiveConfig(subId);
                for (ImsFeatures.Feature f : ImsFeatures.ALL) {
                    if (f.isOn(current)) desired.put(f.id, true);
                }
                desiredFeatures.put(subId, desired);
            }
            desired.put(featureId, enabled);
            PersistableBundle bundle = bundleWithFill(subId, desired);
            boolean verified;
            try {
                try {
                    call(carrierConfigLoader(), "overrideConfig", subId, bundle, true);
                } catch (NoSuchMethodException e) {
                    call(carrierConfigLoader(), "overrideConfig", subId, bundle);
                }
                verified = feature.isOn(effectiveConfig(subId)) == enabled;
            } catch (Throwable direct) {
                // CVE-2025-48617: overrideConfig is blocked for the shell uid. Retry
                // through the instrumentation broker (app uid + adopted shell identity).
                JSONObject r = brokerCall("op", "override", "subId", String.valueOf(subId),
                        "feature", featureId, "enabled", String.valueOf(enabled),
                        "desired", encodeDesired(subId, desired));
                if (!brokerOk(r)) {
                    throw new IllegalStateException(r.optString("error", err(direct)));
                }
                verified = "true".equals(r.optString("verified"));
            }
            return event("imsFeature", "subId", subId, "feature", featureId,
                    "enabled", enabled, "verified", verified);
        } catch (Throwable t) {
            return event("imsFeature", "subId", subId, "feature", featureId,
                    "enabled", enabled, "error", err(t));
        }
    }

    @Override
    public String setImsFeature(int subId, String featureId, boolean enabled) {
        return new JSONArray().put(imsFeatureEvent(subId, featureId, enabled)).toString();
    }

    /**
     * Batch form: many feature changes for one SIM in a single override/broker
     * call instead of one broker launch per feature.
     */
    @Override
    public String setImsFeatures(int subId, String featuresJson) {
        try {
            JSONObject changes = new JSONObject(featuresJson);
            Map<String, Boolean> desired;
            synchronized (desiredFeatures) {
                desired = desiredFeatures.get(subId);
                if (desired == null) {
                    desired = new HashMap<>();
                    PersistableBundle current = effectiveConfig(subId);
                    for (ImsFeatures.Feature f : ImsFeatures.ALL) {
                        if (f.isOn(current)) desired.put(f.id, true);
                    }
                    desiredFeatures.put(subId, desired);
                }
                if (changes.has("_tiktokCountry")) {
                    tiktokCountry = changes.optString("_tiktokCountry", "tw");
                }
                java.util.Iterator<String> keys = changes.keys();
                while (keys.hasNext()) {
                    String id = keys.next();
                    if (ImsFeatures.byId(id) != null) {
                        desired.put(id, changes.optBoolean(id));
                    }
                }
            }
            PersistableBundle bundle = bundleWithFill(subId, desired);
            boolean verified;
            try {
                try {
                    call(carrierConfigLoader(), "overrideConfig", subId, bundle, true);
                } catch (NoSuchMethodException e) {
                    call(carrierConfigLoader(), "overrideConfig", subId, bundle);
                }
                PersistableBundle current = effectiveConfig(subId);
                verified = true;
                for (Map.Entry<String, Boolean> e : desired.entrySet()) {
                    ImsFeatures.Feature f = ImsFeatures.byId(e.getKey());
                    if (f != null && f.isOn(current) != e.getValue()) verified = false;
                }
            } catch (Throwable direct) {
                JSONObject r = brokerCall("op", "override", "subId",
                        String.valueOf(subId), "feature", "batch", "enabled", "true",
                        "desired", encodeDesired(subId, desired));
                if (!brokerOk(r)) {
                    throw new IllegalStateException(r.optString("error", err(direct)));
                }
                verified = "true".equals(r.optString("verified"));
            }
            return new JSONArray().put(event("imsFeatures", "subId", subId,
                    "count", changes.length(), "verified", verified)).toString();
        } catch (Throwable t) {
            return new JSONArray().put(event("imsFeatures", "subId", subId,
                    "error", err(t))).toString();
        }
    }

    @Override
    public String resetImsFeatures(int subId) {
        try {
            desiredFeatures.remove(subId);
            fillExtras.remove(subId);
            try {
                try {
                    call(carrierConfigLoader(), "overrideConfig", subId, null, true);
                } catch (NoSuchMethodException e) {
                    call(carrierConfigLoader(), "overrideConfig", subId, null);
                }
            } catch (Throwable direct) {
                JSONObject r = brokerCall("op", "reset", "subId", String.valueOf(subId));
                if (!brokerOk(r)) {
                    throw new IllegalStateException(r.optString("error", err(direct)));
                }
            }
            return new JSONArray().put(event("resetImsFeatures", "subId", subId)).toString();
        } catch (Throwable t) {
            return new JSONArray().put(event("resetImsFeatures", "subId", subId,
                    "error", err(t))).toString();
        }
    }

    /**
     * Captive-portal validation fix (carrier-ims feature): point Android's connectivity
     * check at a reachable generate_204 endpoint, or restore the default by deleting the
     * override. Read back after writing.
     */
    @Override
    public String setCaptivePortalFix(boolean enabled) {
        return setCaptivePortalPreset(enabled ? "google_cn" : "default");
    }

    /**
     * Point Android's connectivity check at the chosen preset's generate_204
     * endpoint, or restore the default by deleting the override. Read back
     * after writing. Preset idea from pixel-ims-apn-tuner v1.2.3 (MIT).
     */
    @Override
    public String setCaptivePortalPreset(String presetId) {
        int i = CaptivePresets.indexOf(presetId);
        String host = CaptivePresets.HOSTS[i];
        if (host == null) {
            exec("settings delete global captive_portal_http_url");
            exec("settings delete global captive_portal_https_url");
        } else {
            exec("settings put global captive_portal_http_url http://"
                    + host + "/generate_204");
            exec("settings put global captive_portal_https_url https://"
                    + host + "/generate_204");
        }
        String readBack = exec("settings get global captive_portal_https_url");
        boolean verified = host == null
                ? readBack.contains("null") || readBack.trim().isEmpty()
                : readBack.contains(host);
        return new JSONArray().put(event("captivePortalPreset",
                "preset", CaptivePresets.IDS[i], "verified", verified)).toString();
    }


    // ---- carrier data completion (phase 2+3) ----

    private static String shQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    /** Existing APNs for an MCC/MNC via the shell content command. */
    private static JSONArray queryApns(String mcc, String mnc) {
        JSONArray out = new JSONArray();
        if (mcc == null || mnc == null) return out;
        String raw = exec("content query --uri content://telephony/carriers"
                + " --projection _id:name:apn:type"
                + " --where " + shQuote("mcc='" + mcc + "' AND mnc='" + mnc + "'"));
        for (String line : raw.split("\n")) {
            if (!line.startsWith("Row:")) continue;
            JSONObject o = new JSONObject();
            for (String part : line.substring(4).split(", ")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    try { o.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim()); }
                    catch (Exception ignored) { }
                }
            }
            if (o.has("apn")) out.put(o);
        }
        return out;
    }

    private static String markerName(String type) {
        return "PixelIMSNext " + type.toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * Inserts one marked APN from a database row
     * [name, apn, type, protocol, roaming, mmsc, mmsproxy, mmsport, proxy,
     * port, user, password, authtype, mtu, bitmask]. Original APNs are
     * never modified or deleted. Returns true when read-back finds it.
     */
    private static String lastApnError = "";

    private static boolean insertApn(JSONObject item) {
        JSONArray row = item.optJSONArray("row");
        String mcc = item.optString("mcc"), mnc = item.optString("mnc");
        String type = item.optString("type");
        if (row == null || mcc.isEmpty() || type.isEmpty()) return false;
        JSONArray existing = queryApns(mcc, mnc);
        for (int i = 0; i < existing.length(); i++) {
            JSONObject a2 = existing.optJSONObject(i);
            if (a2 != null && markerName(type).equals(a2.optString("name"))) return true;
        }
        String[] cols = {"name", "apn", "type", "protocol", "roaming_protocol",
                "mmsc", "mmsproxy", "mmsport", "proxy", "port", "user",
                "password", "authtype", "mtu", "network_type_bitmask"};
        StringBuilder cmd = new StringBuilder(
                "content insert --uri content://telephony/carriers");
        for (int i = 0; i < cols.length && i < row.length(); i++) {
            String v = i == 0 ? markerName(type) : row.optString(i);
            if (v == null || v.isEmpty()) continue;
            boolean numeric = cols[i].equals("authtype") || cols[i].equals("mtu")
                    || cols[i].equals("network_type_bitmask");
            cmd.append(" --bind ").append(cols[i]).append(numeric ? ":i:" : ":s:")
                    .append(shQuote(v));
        }
        cmd.append(" --bind mcc:s:").append(shQuote(mcc));
        cmd.append(" --bind mnc:s:").append(shQuote(mnc));
        cmd.append(" --bind numeric:s:").append(shQuote(mcc + mnc));
        cmd.append(" --bind current:i:1");
        String out = exec(cmd.toString());
        lastApnError = out == null ? "" : out.trim();
        JSONArray after = queryApns(mcc, mnc);
        for (int i = 0; i < after.length(); i++) {
            JSONObject a = after.optJSONObject(i);
            if (a != null && markerName(type).equals(a.optString("name"))) return true;
        }
        // Shell content insert is denied on Android 18 (no APN write
        // permission for shell). Retry through the broker, which adopts
        // the shell permission identity including WRITE_APN_SETTINGS.
        try {
            String encoded = Base64.encodeToString(item.toString()
                    .getBytes(StandardCharsets.UTF_8),
                    Base64.URL_SAFE | Base64.NO_WRAP);
            JSONObject r = brokerCall("op", "apnInsert", "subId", "0",
                    "item", encoded);
            if (brokerOk(r) && "true".equals(r.optString("verified"))) {
                lastApnError = "";
                return true;
            }
            lastApnError = r.optString("error", lastApnError);
        } catch (Throwable t) {
            lastApnError = err(t);
        }
        return false;
    }

    private static boolean deleteMarkedApn(JSONObject item) {
        String mcc = item.optString("mcc"), mnc = item.optString("mnc");
        String type = item.optString("type");
        exec("content delete --uri content://telephony/carriers --where "
                + shQuote("name='" + markerName(type) + "' AND mcc='" + mcc
                        + "' AND mnc='" + mnc + "'"));
        JSONArray after = queryApns(mcc, mnc);
        for (int i = 0; i < after.length(); i++) {
            JSONObject a = after.optJSONObject(i);
            if (a != null && markerName(type).equals(a.optString("name"))) {
                try {
                    String encoded = Base64.encodeToString(item.toString()
                            .getBytes(StandardCharsets.UTF_8),
                            Base64.URL_SAFE | Base64.NO_WRAP);
                    JSONObject r = brokerCall("op", "apnDelete", "subId", "0",
                            "item", encoded);
                    return brokerOk(r)
                            && "true".equals(r.optString("verified"));
                } catch (Throwable t) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Reapplies the override bundle (features + fill extras) with read-back. */
    private boolean applyOverride(int subId) {
        Map<String, Boolean> desired = desiredFeatures.get(subId);
        if (desired == null) {
            desired = new HashMap<>();
            try {
                PersistableBundle current = effectiveConfig(subId);
                for (ImsFeatures.Feature f : ImsFeatures.ALL) {
                    if (f.isOn(current)) desired.put(f.id, true);
                }
            } catch (Throwable ignored) {
            }
            desiredFeatures.put(subId, desired);
        }
        PersistableBundle bundle = bundleWithFill(subId, desired);
        try {
            try {
                call(carrierConfigLoader(), "overrideConfig", subId, bundle, true);
            } catch (NoSuchMethodException e) {
                call(carrierConfigLoader(), "overrideConfig", subId, bundle);
            }
            return true;
        } catch (Throwable direct) {
            try {
                JSONObject r = brokerCall("op", "override", "subId",
                        String.valueOf(subId), "feature", "batch", "enabled", "true",
                        "desired", encodeDesired(subId, desired));
                return brokerOk(r);
            } catch (Exception e) {
                return false;
            }
        }
    }

    /**
     * Applies completion items: marked APN inserts plus CarrierConfig
     * extras merged into the override bundle. APN write failure (shell
     * lacks WRITE_APN_SETTINGS on this build) is reported per item so the
     * app can degrade to manual guidance instead of claiming success.
     */
    @Override
    public String applyCarrierFill(int subId, String itemsJson) {
        JSONArray events = new JSONArray();
        try {
            JSONArray items = new JSONArray(itemsJson);
            JSONObject fill = fillExtras.get(subId);
            if (fill == null) { fill = new JSONObject(); fillExtras.put(subId, fill); }
            boolean ccChanged = false;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                if ("apn".equals(it.optString("kind"))) {
                    boolean ok = insertApn(it);
                    events.put(event("carrierFillApn", "subId", subId,
                            "id", it.optString("id"), "action", it.optString("action"),
                            "verified", ok,
                            ok ? "note" : "error",
                            ok ? "inserted" : "apnWriteFailed",
                            "detail", ok ? "" : lastApnError));
                } else if ("cc".equals(it.optString("kind"))) {
                    fill.put(it.optString("key"), new JSONObject()
                            .put("t", it.optString("ccType", "s"))
                            .put("v", it.opt("ccValue")));
                    ccChanged = true;
                    events.put(event("carrierFillCc", "subId", subId,
                            "id", it.optString("id"), "action", it.optString("action"),
                            "verified", true));
                }
            }
            if (ccChanged) {
                boolean ok = applyOverride(subId);
                events.put(event("carrierFillOverride", "subId", subId, "verified", ok,
                        ok ? "note" : "error", ok ? "applied" : "overrideFailed"));
            }
        } catch (Throwable t) {
            events.put(event("carrierFill", "subId", subId, "error", err(t)));
        }
        return events.toString();
    }

    /**
     * Rolls completion back. onlyOverrides=true is the instability path:
     * override items are removed (factory values return) and missing-data
     * fills are kept. false removes everything this app completed.
     */
    @Override
    public String rollbackCarrierFill(int subId, String itemsJson, boolean onlyOverrides) {
        JSONArray events = new JSONArray();
        try {
            JSONArray items = new JSONArray(itemsJson);
            JSONObject fill = fillExtras.get(subId);
            boolean ccChanged = false;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                if (onlyOverrides && !"override".equals(it.optString("action"))) continue;
                if ("apn".equals(it.optString("kind"))) {
                    boolean ok = deleteMarkedApn(it);
                    events.put(event("carrierFillRollbackApn", "subId", subId,
                            "id", it.optString("id"), "verified", ok));
                } else if ("cc".equals(it.optString("kind")) && fill != null) {
                    fill.remove(it.optString("key"));
                    ccChanged = true;
                    events.put(event("carrierFillRollbackCc", "subId", subId,
                            "id", it.optString("id"), "verified", true));
                }
            }
            if (ccChanged) {
                boolean ok = applyOverride(subId);
                events.put(event("carrierFillOverride", "subId", subId, "verified", ok,
                        ok ? "note" : "error", ok ? "applied" : "overrideFailed"));
            }
        } catch (Throwable t) {
            events.put(event("carrierFillRollback", "subId", subId, "error", err(t)));
        }
        return events.toString();
    }

    @Override
    public String fixAll() {
        JSONArray events = new JSONArray();
        try {
            int dds = defaultDataSub();
            for (int sub : activeSubs()) {
                if (sub != dds) {
                    events.put(autoDataSwitchEvent(sub, true));
                    // Only the non-data SIM needs Wi-Fi Calling forced on; leave the
                    // data SIM's own calling preference alone.
                    events.put(wfcEvent(sub, true));
                }
                events.put(crossSimEvent(sub, true));
            }
        } catch (Throwable t) {
            events.put(event("readSims", "error", err(t)));
        }
        putIwlanExcluded(events, true);
        return events.toString();
    }
}

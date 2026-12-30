package io.github.xin0aini.pixelimsnext;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.telephony.CarrierConfigManager;
import android.util.Base64;

import org.json.JSONObject;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Instrumentation broker for carrier-config overrides.
 *
 * Since the October 2025 security patch (CVE-2025-48617), Android rejects
 * {@code ICarrierConfigLoader.overrideConfig} when the calling uid is shell, which is
 * exactly the identity a Shizuku user service runs as. The community workaround (as used
 * by Pixel IMS) is to start an instrumentation of this same app from shell: the broker
 * runs under the app's own uid, adopts the shell permission identity through
 * UiAutomation (which grants MODIFY_PHONE_STATE), and only then calls overrideConfig,
 * so the shell-uid check no longer triggers. Implemented here from scratch.
 *
 * Started by PrivService via:
 *   am instrument -w --no-restart -e op override -e subId 5 -e desired <base64> \
 *       io.github.xin0aini.pixelimsnext/.BrokerInstrumentation
 * Results come back as INSTRUMENTATION_RESULT key=value lines.
 */
public class BrokerInstrumentation extends Instrumentation {

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        // The broker shares the app process; telephony calls (manual network
        // selection especially) can block for seconds, so never run them on
        // the main thread or the UI ANRs and instrumentation is killed.
        android.os.HandlerThread worker = new android.os.HandlerThread("broker");
        worker.start();
        new android.os.Handler(worker.getLooper()).post(() -> {
            try {
                execute(arguments);
            } catch (Throwable ignored) {
            } finally {
                worker.quitSafely();
            }
        });
    }

    private void execute(Bundle arguments) {
        Bundle result = new Bundle();
        try {
            getUiAutomation().adoptShellPermissionIdentity(
                    "android.permission.MODIFY_PHONE_STATE",
                    "android.permission.READ_PRIVILEGED_PHONE_STATE",
                    "android.permission.WRITE_APN_SETTINGS");
            try {
                run(arguments == null ? new Bundle() : arguments, result);
                result.putString("ok", "true");
            } finally {
                getUiAutomation().dropShellPermissionIdentity();
            }
            finishOnMain(Activity.RESULT_OK, result);
        } catch (Throwable t) {
            result.putString("ok", "false");
            result.putString("error", describe(t));
            finishOnMain(Activity.RESULT_CANCELED, result);
        }
    }

    private void finishOnMain(int code, Bundle result) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                finish(code, result);
            } catch (Throwable ignored) {
            }
        });
    }

    /**
     * Runs a modem network-selection call with a bounded wait. The synchronous
     * API blocks until the modem finishes searching, which can take minutes
     * for an unregistrable network; the request itself is already submitted
     * to telephony service, so report pending instead of timing out.
     * Returns true if still running after the wait.
     */
    private static boolean runBounded(Runnable call) throws InterruptedException {
        Thread t = new Thread(call);
        t.start();
        t.join(15000);
        return t.isAlive();
    }


    /**
     * Locks manual selection onto a network this SIM is rejected by.
     * Every SIM differs, so: use the rejected PLMN saved for this SIM if
     * there is one (fast path); otherwise scan available networks (the same
     * list Settings shows), try them one by one (forbidden-marked first),
     * and lock the first that leaves the SIM uncamped in manual mode.
     * The winner is saved per SIM (keyed by ICCID), so a different SIM
     * rescans. Runs on the broker worker thread; may take minutes.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private String lockRejectedNetwork(Context context, int subId,
            android.telephony.TelephonyManager tm, Bundle result) throws Exception {
        String simKey = simKey(context, subId);
        android.content.SharedPreferences prefs =
                context.getSharedPreferences("networkBlock", Context.MODE_PRIVATE);
        String cached = prefs.getString(simKey, null);
        if (cached != null && !isLocalPlmn(context, subId, cached)) {
            // A cached foreign PLMN can look locked for a while, then
            // telephony reverts to automatic when the search fails.
            prefs.edit().remove(simKey).apply();
            cached = null;
        }
        if (cached != null && tryCandidate(tm, cached)) {
            result.putString("scanInfo", "cached=" + cached);
            return cached;
        }
        if (cached != null) prefs.edit().remove(simKey).apply();

        java.util.List<String[]> candidates = new ArrayList<>();
        StringBuilder info = new StringBuilder();
        // Real network scan via requestNetworkScan (the Settings list).
        // getCellNetworkScanResults does not exist on this build.
        try {
            java.util.Set<String> scannedPlmns = networkScan(tm);
            java.util.Set<String> forbiddenPlmns = new java.util.HashSet<>();
            try {
                String[] forbidden = tm.getForbiddenPlmns();
                if (forbidden != null) {
                    forbiddenPlmns.addAll(java.util.Arrays.asList(forbidden));
                }
            } catch (Throwable ignored) {
            }
            for (String plmn : scannedPlmns) {
                candidates.add(new String[]{plmn,
                        forbiddenPlmns.contains(plmn) ? "3" : "1"});
            }
            info.append("scan=").append(candidates.size()).append(' ');
        } catch (Throwable t) {
            info.append("scan:").append(describe(t)).append(' ');
        }
        if (candidates.isEmpty()) {
            // Fallback: PLMNs present in cell info across subscriptions.
            for (String[] op : scanOperators(context, subId, result)) {
                if ("1".equals(op[1])) candidates.add(op);
            }
            info.append("cellInfoCandidates=").append(candidates.size()).append(' ');
        }
        if (candidates.isEmpty()) {
            throw new IllegalStateException(
                    "network scan found no networks [" + info.toString().trim() + "]");
        }
        // Intersection first: local scanned networks that the SIM itself
        // marks forbidden (FPLMN) are known-unconnectable here; lock one
        // directly. Only when there is no overlap, try the rest one by one.
        java.util.List<String> ordered = new ArrayList<>();
        for (String[] c : candidates) {
            if ("3".equals(c[1]) && !ordered.contains(c[0])) ordered.add(c[0]);
        }
        boolean hasOverlap = !ordered.isEmpty();
        info.append(hasOverlap ? "overlap=" : "noOverlap ");
        if (!hasOverlap) {
            for (String[] c : candidates) {
                if (!ordered.contains(c[0])) ordered.add(c[0]);
            }
        }
        info.append("trying=").append(ordered);
        result.putString("scanInfo", info.toString());
        for (String candidate : ordered) {
            if (tryCandidate(tm, candidate)) {
                prefs.edit().putString(simKey, candidate).apply();
                return candidate;
            }
        }
        // Nothing rejected: restore automatic rather than camp somewhere.
        runBounded(tm::setNetworkSelectionModeAutomatic);
        throw new IllegalStateException(
                "no rejected network found [" + info.toString().trim() + "]");
    }

    /**
     * Tries manual selection on one PLMN. Success = manual mode stays and
     * the SIM does not camp on it (registration rejected).
     */
    private boolean tryCandidate(android.telephony.TelephonyManager tm, String plmn)
            throws Exception {
        runBounded(() -> tm.setNetworkSelectionModeManual(plmn, true));
        // Observe ~90s: a wrong lock can persist tens of seconds before reverting. a wrong lock reverts to automatic or
        // camps within seconds. Only a manual lock that persists with the
        // SIM uncamped counts as rejected. Slow is fine; wrong is not.
        for (int i = 0; i < 45; i++) {
            Thread.sleep(2000);
            boolean manual = tm.getNetworkSelectionMode()
                    == android.telephony.TelephonyManager
                            .NETWORK_SELECTION_MODE_MANUAL;
            if (!manual) return false;
            if (!plmn.equals(tm.getManualNetworkSelectionPlmn())) return false;
            if (plmn.equals(tm.getNetworkOperator())) return false;
        }
        return true;
    }



    /** One-shot network scan; returns PLMNs seen. Blocks up to ~2 minutes. */
    @android.annotation.SuppressLint("MissingPermission")
    private java.util.Set<String> networkScan(
            android.telephony.TelephonyManager tm) throws Exception {
        java.util.Set<String> plmns =
                java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(1);
        android.telephony.RadioAccessSpecifier[] specifiers = {
                new android.telephony.RadioAccessSpecifier(1, null, null),
                new android.telephony.RadioAccessSpecifier(2, null, null),
                new android.telephony.RadioAccessSpecifier(3, null, null),
                new android.telephony.RadioAccessSpecifier(6, null, null),
        };
        android.telephony.NetworkScanRequest request =
                new android.telephony.NetworkScanRequest(
                        android.telephony.NetworkScanRequest.SCAN_TYPE_ONE_SHOT,
                        specifiers, 5, 120, true, 5, null);
        android.telephony.TelephonyScanManager.NetworkScanCallback callback =
                new android.telephony.TelephonyScanManager.NetworkScanCallback() {
                    @Override
                    public void onResults(
                            java.util.List<android.telephony.CellInfo> results) {
                        if (results == null) return;
                        for (android.telephony.CellInfo cell : results) {
                            try {
                                android.telephony.CellIdentity id =
                                        cell.getCellIdentity();
                                if (id == null) continue;
                                String mcc = (String) call(id, "getMccString");
                                String mnc = (String) call(id, "getMncString");
                                if (mcc != null && mnc != null) plmns.add(mcc + mnc);
                            } catch (Throwable ignored) {
                            }
                        }
                    }

                    @Override
                    public void onComplete() {
                        done.countDown();
                    }

                    @Override
                    public void onError(int error) {
                        done.countDown();
                    }
                };
        android.telephony.NetworkScan scan = tm.requestNetworkScan(request,
                java.util.concurrent.Executors.newSingleThreadExecutor(), callback);
        done.await(130, java.util.concurrent.TimeUnit.SECONDS);
        try {
            if (scan != null) scan.stopScan();
        } catch (Throwable ignored) {
        }
        return plmns;
    }

    private boolean isLocalPlmn(Context context, int subId, String plmn) {
        if (plmn == null || plmn.length() < 3) return false;
        String mcc = plmn.substring(0, 3);
        try {
            for (String[] op : scanOperators(context, subId, new Bundle())) {
                if ("1".equals(op[1]) && op[0].length() >= 3
                        && mcc.equals(op[0].substring(0, 3))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String simKey(Context context, int subId) {
        try {
            android.telephony.SubscriptionManager sm =
                    (android.telephony.SubscriptionManager) context.getSystemService(
                            Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            android.telephony.SubscriptionInfo info =
                    sm.getActiveSubscriptionInfo(subId);
            if (info != null && info.getIccId() != null) {
                return "sim_" + Integer.toHexString(info.getIccId().hashCode());
            }
        } catch (Throwable ignored) {
        }
        return "sub_" + subId;
    }

    private void run(Bundle args, Bundle result) throws Exception {
        String op = args.getString("op", "");
        int subId = Integer.parseInt(args.getString("subId", "-1"));
        Context context = getTargetContext();
        switch (op) {
            case "override": {
                Map<String, Boolean> desired = decodeDesired(args.getString("desired", ""));
                PersistableBundle bundle = ImsFeatures.bundleFor(desired, decodeCountry(args.getString("desired", "")));
                applyFillExtras(bundle, args.getString("desired", ""));
                overrideConfig(context, subId, bundle);
                String featureId = args.getString("feature", "");
                ImsFeatures.Feature feature = ImsFeatures.byId(featureId);
                if (feature != null) {
                    boolean enabled = Boolean.parseBoolean(args.getString("enabled", "false"));
                    PersistableBundle current = carrierConfig(context)
                            .getConfigForSubId(subId);
                    result.putString("verified",
                            String.valueOf(feature.isOn(current) == enabled));
                } else {
                    boolean all = true;
                    PersistableBundle current = carrierConfig(context)
                            .getConfigForSubId(subId);
                    for (Map.Entry<String, Boolean> e : desired.entrySet()) {
                        ImsFeatures.Feature f = ImsFeatures.byId(e.getKey());
                        if (f != null && f.isOn(current) != e.getValue()) all = false;
                    }
                    result.putString("verified", String.valueOf(all));
                }
                break;
            }
            case "reset":
                overrideConfig(context, subId, null);
                result.putString("verified", "true");
                break;
            case "wfcSet": {
                boolean enabled = Boolean.parseBoolean(args.getString("enabled", "false"));
                Object mm = mmTel(context, subId);
                call(mm, "setVoWiFiSettingEnabled", enabled);
                if (enabled) {
                    call(mm, "setVoWiFiRoamingSettingEnabled", true);
                    call(mm, "setVoWiFiModeSetting", PrivService.WIFI_MODE_WIFI_PREFERRED);
                    call(mm, "setVoWiFiRoamingModeSetting",
                            PrivService.WIFI_MODE_WIFI_PREFERRED);
                }
                putWfcState(mm, result);
                result.putString("verified", String.valueOf(
                        Boolean.parseBoolean(result.getString("wfcEnabled", "false"))
                                == enabled));
                break;
            }
            case "netGet": {
                android.telephony.TelephonyManager tm = telephony(context, subId);
                boolean blocked = tm.getNetworkSelectionMode()
                        == android.telephony.TelephonyManager.NETWORK_SELECTION_MODE_MANUAL;
                result.putString("networkBlocked", String.valueOf(blocked));
                String plmn = tm.getManualNetworkSelectionPlmn();
                result.putString("manualPlmn", plmn == null ? "" : plmn);
                break;
            }
            case "netBlockSet": {
                boolean enabled = Boolean.parseBoolean(args.getString("enabled", "false"));
                android.telephony.TelephonyManager tm = telephony(context, subId);
                String plmn = tm.getManualNetworkSelectionPlmn();
                boolean blocked;
                if (enabled) {
                    plmn = lockRejectedNetwork(context, subId, tm, result);
                    blocked = tm.getNetworkSelectionMode()
                            == android.telephony.TelephonyManager
                                    .NETWORK_SELECTION_MODE_MANUAL;
                } else {
                    runBounded(tm::setNetworkSelectionModeAutomatic);
                    Thread.sleep(500);
                    blocked = tm.getNetworkSelectionMode()
                            == android.telephony.TelephonyManager
                                    .NETWORK_SELECTION_MODE_MANUAL;
                }
                result.putString("networkBlocked", String.valueOf(blocked));
                result.putString("manualPlmn", plmn == null ? "" : plmn);
                result.putString("verified", String.valueOf(blocked == enabled));
                break;
            }
            case "wfcRoamingSet": {
                boolean enabled = Boolean.parseBoolean(args.getString("enabled", "false"));
                Object mm = mmTel(context, subId);
                call(mm, "setVoWiFiRoamingSettingEnabled", enabled);
                if (enabled) {
                    call(mm, "setVoWiFiRoamingModeSetting",
                            PrivService.WIFI_MODE_WIFI_PREFERRED);
                }
                putWfcState(mm, result);
                result.putString("verified", String.valueOf(
                        Boolean.parseBoolean(
                                result.getString("wfcRoamingEnabled", "false")) == enabled));
                break;
            }
            case "wfcGet":
                putWfcState(mmTel(context, subId), result);
                break;
            case "apnInsert":
            case "apnDelete": {
                // APN write via adopted shell identity: the shell content
                // command is denied on Android 18, but WRITE_APN_SETTINGS
                // adopted here may still be honored by TelephonyProvider.
                // Read back and report verified honestly either way.
                String json = new String(Base64.decode(
                        args.getString("item", ""), Base64.URL_SAFE),
                        StandardCharsets.UTF_8);
                JSONObject item = new JSONObject(json);
                String type = item.optString("type");
                String name = "PixelIMSNext "
                        + type.toUpperCase(java.util.Locale.ROOT);
                android.net.Uri uri = android.net.Uri.parse(
                        "content://telephony/carriers");
                String where = "name=? AND mcc=? AND mnc=?";
                String[] whereArgs = {name, item.optString("mcc"),
                        item.optString("mnc")};
                if ("apnDelete".equals(op)) {
                    context.getContentResolver().delete(uri, where, whereArgs);
                } else if (!apnExists(context, uri, where, whereArgs)) {
                    org.json.JSONArray row = item.optJSONArray("row");
                    String[] cols = {"name", "apn", "type", "protocol",
                            "roaming_protocol", "mmsc", "mmsproxy", "mmsport",
                            "proxy", "port", "user", "password", "authtype",
                            "mtu", "network_type_bitmask"};
                    android.content.ContentValues values =
                            new android.content.ContentValues();
                    for (int i = 0; row != null && i < cols.length
                            && i < row.length(); i++) {
                        String v = i == 0 ? name : row.optString(i);
                        if (v == null || v.isEmpty()) continue;
                        if (cols[i].equals("authtype") || cols[i].equals("mtu")
                                || cols[i].equals("network_type_bitmask")) {
                            try { values.put(cols[i], Integer.parseInt(v)); }
                            catch (NumberFormatException ignored) { }
                        } else {
                            values.put(cols[i], v);
                        }
                    }
                    values.put("mcc", item.optString("mcc"));
                    values.put("mnc", item.optString("mnc"));
                    values.put("numeric", item.optString("mcc")
                            + item.optString("mnc"));
                    values.put("current", 1);
                    context.getContentResolver().insert(uri, values);
                }
                boolean exists = apnExists(context, uri, where, whereArgs);
                result.putString("verified", String.valueOf(
                        "apnDelete".equals(op) ? !exists : exists));
                break;
            }
            default:
                throw new IllegalArgumentException("unknown op " + op);
        }
    }

    private static boolean apnExists(Context context, android.net.Uri uri,
            String where, String[] whereArgs) {
        try (android.database.Cursor c = context.getContentResolver().query(
                uri, new String[]{"_id"}, where, whereArgs, null)) {
            return c != null && c.moveToFirst();
        } catch (Throwable t) {
            return false;
        }
    }

    private static CarrierConfigManager carrierConfig(Context context) {
        return context.getSystemService(CarrierConfigManager.class);
    }

    /**
     * Session-only override (persistent=false): newer Android builds reject persistent
     * overrides from non-system callers, so the app re-applies after reboot instead
     * (auto-apply). Falls back to the two-argument form on older builds.
     */
    private static void overrideConfig(Context context, int subId, PersistableBundle bundle)
            throws Exception {
        Object manager = carrierConfig(context);
        try {
            call(manager, "overrideConfig", subId, bundle, false);
        } catch (NoSuchMethodException e) {
            call(manager, "overrideConfig", subId, bundle);
        }
    }

    /**
     * Scans available networks (the same list Settings' manual network selection
     * shows) and returns [plmn, state] pairs; state 1 available, 2 current,
     * 3 forbidden. Tries TelephonyManager's hidden getAvailableNetworks first,
     * then ITelephony variants. Diagnostics land in result["scanInfo"] so a
     * failure is visible in the app log instead of a bare "not found".
     * The scan can take a while.
     */
    private static java.util.List<String[]> scanOperators(
            Context context, int subId, Bundle result) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        StringBuilder info = new StringBuilder();
        // SIM forbidden-PLMN list first: no radio scan needed, and it is exactly
        // the "cannot register" set for this card.
        try {
            Object forbidden = call(telephony(context, subId), "getForbiddenPlmns");
            if (forbidden instanceof String[]) {
                for (String plmn : (String[]) forbidden) {
                    if (plmn != null && !plmn.isEmpty()) {
                        out.add(new String[]{plmn, "3"});
                    }
                }
            }
            info.append("forbiddenPlmns=").append(out.size()).append(' ');
        } catch (Throwable t) {
            info.append("forbiddenPlmns:").append(describe(t)).append(' ');
        }
        // No blocking radio scan here: getCellNetworkScanResults can block for
        // minutes and wedged the app. Derive present PLMNs from cached cell
        // info instead; the caller then locks an absent local PLMN.
        try {
            // The blocked SIM itself may not be camped, so its cell info is
            // empty; collect present PLMNs from every active subscription
            // (the data SIM knows the local MCC).
            java.util.Set<Integer> subs = new java.util.HashSet<>();
            subs.add(subId);
            try {
                android.telephony.SubscriptionManager sm =
                        (android.telephony.SubscriptionManager) context.getSystemService(
                                Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                java.util.List<android.telephony.SubscriptionInfo> active =
                        sm.getActiveSubscriptionInfoList();
                if (active != null) {
                    for (android.telephony.SubscriptionInfo si : active) {
                        subs.add(si.getSubscriptionId());
                    }
                }
            } catch (Throwable ignored) {
            }
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (int sub : subs) {
                java.util.List<android.telephony.CellInfo> cells =
                        telephony(context, sub).getAllCellInfo();
                if (cells == null) continue;
                for (android.telephony.CellInfo cell : cells) {
                    android.telephony.CellIdentity id = cell.getCellIdentity();
                    if (id == null) continue;
                    String mcc = (String) call(id, "getMccString");
                    String mnc = (String) call(id, "getMncString");
                    if (mcc == null || mnc == null) continue;
                    String plmn = mcc + mnc;
                    if (seen.add(plmn)) out.add(new String[]{plmn, "1"});
                }
                String serving = telephony(context, sub).getNetworkOperator();
                if (serving != null && serving.length() >= 5 && seen.add(serving)) {
                    out.add(new String[]{serving, "1"});
                }
            }
            info.append("cellInfo=").append(seen.size()).append(' ');
        } catch (Throwable t) {
            info.append("cellInfo:").append(describe(t)).append(' ');
        }
        info.append("ops=");
        for (String[] op : out) info.append(op[0]).append(':').append(op[1]).append(',');
        String text = info.toString().trim();
        if (text.length() > 240) text = text.substring(0, 240);
        result.putString("scanInfo", text);
        return out;
    }

    /**
     * A local PLMN absent from the scan and different from the home PLMN, so the
     * SIM cannot register on it here. Null if none can be derived.
     */
    private static String absentPlmn(Context context, int subId,
            java.util.Set<String> present) {
        String home = null;
        try {
            android.telephony.SubscriptionManager sm =
                    (android.telephony.SubscriptionManager) context.getSystemService(
                            Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            android.telephony.SubscriptionInfo info = sm.getActiveSubscriptionInfo(subId);
            if (info != null) home = info.getMccString() + info.getMncString();
        } catch (Throwable ignored) {
        }
        String mcc = null;
        for (String plmn : present) {
            if (plmn.length() >= 5 && !plmn.equals(home)) {
                mcc = plmn.substring(0, 3);
                break;
            }
        }
        if (mcc == null) return null;
        for (int mnc = 99; mnc >= 0; mnc--) {
            String candidate = mcc + String.format("%02d", mnc);
            if (!present.contains(candidate) && !candidate.equals(home)) {
                return candidate;
            }
        }
        return null;
    }

    private static android.telephony.TelephonyManager telephony(Context context, int subId) {
        android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager)
                context.getSystemService(Context.TELEPHONY_SERVICE);
        return tm.createForSubscriptionId(subId);
    }

    /**
     * Scans available networks via the hidden ITelephony.getAvailableNetworks
     * (what Settings' manual network selection uses) and returns the numeric PLMN
     * of a forbidden network, or null. OperatorInfo state: 1 available,
     * 2 current, 3 forbidden. The scan can take a while.
     */
    private static String findForbiddenPlmn(int subId) {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Object binder = serviceManager.getMethod("getService", String.class)
                    .invoke(null, "phone");
            Class<?> stub = Class.forName("com.android.internal.telephony.ITelephony$Stub");
            Object telephony = stub.getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, binder);
            Object scan;
            try {
                scan = call(telephony, "getAvailableNetworks", subId);
            } catch (NoSuchMethodException e) {
                scan = call(telephony, "getAvailableNetworksForSubscription", subId);
            }
            if (scan == null) return null;
            java.util.List<?> operators = (java.util.List<?>) call(scan, "getOperators");
            if (operators == null) return null;
            for (Object operator : operators) {
                int state = (Integer) call(operator, "getState");
                if (state == 3) {
                    String numeric = (String) call(operator, "getOperatorNumeric");
                    if (numeric != null && !numeric.isEmpty()) return numeric;
                }
            }
        } catch (Throwable ignored) {
            // Fall through: caller keeps an existing manual selection or fails.
        }
        return null;
    }

    private static Object mmTel(Context context, int subId) throws Exception {
        Object imsManager = context.getSystemService(
                Class.forName("android.telephony.ims.ImsManager"));
        if (imsManager == null) throw new IllegalStateException("no ImsManager");
        return call(imsManager, "getImsMmTelManager", subId);
    }

    private static void putWfcState(Object mm, Bundle result) throws Exception {
        result.putString("wfcEnabled",
                String.valueOf((Boolean) call(mm, "isVoWiFiSettingEnabled")));
        result.putString("wfcRoamingEnabled",
                String.valueOf((Boolean) call(mm, "isVoWiFiRoamingSettingEnabled")));
    }


    /** Carrier-completion extras encoded alongside the desired features. */
    private static void applyFillExtras(PersistableBundle bundle, String encoded) {
        try {
            String json = new String(Base64.decode(encoded, Base64.URL_SAFE),
                    StandardCharsets.UTF_8);
            JSONObject fill = new JSONObject(json).optJSONObject("_fill");
            if (fill == null) return;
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
        } catch (Exception ignored) {
        }
    }

    private static String decodeCountry(String encoded) {
        try {
            String json = new String(Base64.decode(encoded, Base64.URL_SAFE),
                    StandardCharsets.UTF_8);
            return new JSONObject(json).optString("_tiktokCountry", "tw");
        } catch (Exception e) {
            return "tw";
        }
    }

    private static Map<String, Boolean> decodeDesired(String encoded) throws Exception {
        Map<String, Boolean> desired = new HashMap<>();
        if (encoded == null || encoded.isEmpty()) return desired;
        String json = new String(Base64.decode(encoded, Base64.URL_SAFE),
                StandardCharsets.UTF_8);
        JSONObject obj = new JSONObject(json);
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!key.startsWith("_")) desired.put(key, obj.optBoolean(key));
        }
        return desired;
    }

    private static Object call(Object target, String method, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                try {
                    return m.invoke(target, args);
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Exception) throw (Exception) cause;
                    throw e;
                }
            }
        }
        throw new NoSuchMethodException(method + "/" + args.length);
    }

    private static String describe(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}

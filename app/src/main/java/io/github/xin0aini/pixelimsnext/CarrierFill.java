package io.github.xin0aini.pixelimsnext;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/**
 * Phase 2+3: complete the carrier data Pixel is missing, per enabled IMS
 * switch, from the built-in profile database.
 *
 * Rules (user-decided mechanism):
 *  - Only data needed by switches that are ON is completed.
 *  - Missing items (no APN of that type, empty/zero CarrierConfig value)
 *    are filled directly.
 *  - Outdated factory items (value present but different from the profile
 *    while the related feature is on and IMS is not registered) are
 *    overridden first, with the factory value snapshotted.
 *  - After an override, an observation window runs (CarrierWatchService):
 *    silent stability sampling plus the user's own call tests. Call
 *    success confirms and keeps the override; call failure or instability
 *    rolls back to missing-only completion (override removed, factory
 *    value restored, fills kept). No test: 24 h or next reboot, judged by
 *    the silent samples.
 *  - Low-confidence matches (same MCC/MNC rule unconfirmed, generic
 *    fallback) never override; generic never writes at all.
 *
 * State is persisted per SIM identity so detection/rollback survive the
 * app being killed and reboot (see CarrierWatchService / job / boot).
 */
public final class CarrierFill {

    public static final String STATE_IDLE = "idle";
    public static final String STATE_MISSING = "missing";
    public static final String STATE_OBSERVING = "observing";
    public static final String STATE_VERIFIED = "verified";
    public static final String STATE_ROLLEDBACK = "rolledback";
    public static final String STATE_FAILED = "failed";

    static final long OBSERVE_MS = 24L * 60 * 60 * 1000;
    static final int MAX_DROPS = 3;

    private CarrierFill() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    public static int bootCount(Context ctx) {
        try {
            return Settings.Global.getInt(ctx.getContentResolver(),
                    Settings.Global.BOOT_COUNT, -1);
        } catch (Exception e) {
            return -1;
        }
    }

    /** Stable per-SIM key: MCC/MNC + ICCID prefix (never the full ICCID). */
    public static String simKey(JSONObject sub) {
        return sub.optString("homeMcc") + sub.optString("homeMnc")
                + "|" + sub.optString("iccidPrefix", "?");
    }

    // ---- persisted state ----

    public static JSONObject loadAll(Context ctx) {
        try {
            return new JSONObject(prefs(ctx).getString("carrierFill", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static JSONObject load(Context ctx, String key) {
        JSONObject o = loadAll(ctx).optJSONObject(key);
        return o == null ? new JSONObject() : o;
    }

    public static synchronized void save(Context ctx, String key, JSONObject state) {
        try {
            JSONObject all = loadAll(ctx);
            all.put(key, state);
            prefs(ctx).edit().putString("carrierFill", all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Append-only persistent log; MainActivity drains it into the log tab. */
    public static synchronized void log(Context ctx, String line) {
        String time = new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date());
        String cur = prefs(ctx).getString("carrierFillLog", "");
        String next = (cur.isEmpty() ? "" : cur + "\n") + "[" + time + "] " + line;
        if (next.length() > 20000) next = next.substring(next.length() - 20000);
        prefs(ctx).edit().putString("carrierFillLog", next).apply();
    }

    public static String drainLog(Context ctx) {
        String cur = prefs(ctx).getString("carrierFillLog", "");
        if (!cur.isEmpty()) prefs(ctx).edit().remove("carrierFillLog").apply();
        return cur;
    }

    // ---- planning ----

    /**
     * Computes the completion plan for one SIM from its status object
     * (features, imsRegistered, apns, ccValues from PrivService) and the
     * matched profile. Returns {kind, confidence, missing, overrides,
     * items:[...], hash}. Items carry everything PrivService needs to
     * write and to roll back, including factory snapshots.
     */
    public static JSONObject plan(Context ctx, JSONObject sub) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        try {
            String mcc = sub.optString("homeMcc");
            String mnc = sub.optString("homeMnc");
            CarrierDb.Match match = CarrierDb.match(ctx, mcc + mnc,
                    sub.optString("spn", null), sub.optString("gid1", null),
                    sub.optString("imsiPrefix", null),
                    sub.optString("iccidPrefix", null),
                    sub.optInt("carrierId", -1));
            out.put("kind", match.kind);
            boolean high = "mvno".equals(match.kind) || "exact".equals(match.kind)
                    || "carrierId".equals(match.kind);
            out.put("confidence", high ? "high" : "low");
            CarrierDb.Profile prof = match.profile;
            if (prof == null) { // generic fallback: display only, never write
                out.put("items", items);
                out.put("missing", 0);
                out.put("overrides", 0);
                out.put("hash", "generic");
                return out;
            }

            JSONObject feats = sub.optJSONObject("features");
            java.util.function.Predicate<String> on =
                    id -> feats != null && feats.optBoolean(id);
            boolean imsOn = on.test("volte") || on.test("vowifi") || on.test("vonr")
                    || on.test("vilte") || on.test("ussdIms")
                    || on.test("crossSimCarrier") || on.test("wfcRoamingCarrier")
                    || sub.optBoolean("wfcEnabled") || sub.optBoolean("crossSim");
            boolean utOn = on.test("ut");
            boolean registered = sub.optBoolean("imsRegistered");

            // Existing APNs by type.
            Set<String> existingTypes = new HashSet<>();
            java.util.Map<String, String> existingApn = new java.util.HashMap<>();
            JSONArray apns = sub.optJSONArray("apns");
            for (int i = 0; apns != null && i < apns.length(); i++) {
                JSONObject a = apns.optJSONObject(i);
                if (a == null) continue;
                for (String t : a.optString("type").split(",")) {
                    String type = t.trim();
                    if (type.isEmpty()) continue;
                    existingTypes.add(type);
                    if (!existingApn.containsKey(type)) {
                        existingApn.put(type, a.optString("apn"));
                    }
                }
            }

            // APN completion, gated by the switches that need each type.
            if (imsOn) {
                apnItem(items, prof, mcc, mnc, "ims", existingTypes, existingApn,
                        high, registered);
                apnItem(items, prof, mcc, mnc, "mms", existingTypes, existingApn,
                        false, registered); // MMS: fill only, never override
            }
            if (utOn) {
                apnItem(items, prof, mcc, mnc, "xcap", existingTypes, existingApn,
                        high, registered);
            }

            // CarrierConfig parameter completion (merged into overrideConfig).
            JSONObject ccv = sub.optJSONObject("ccValues");
            if (imsOn) {
                int mtu = prof.cc == null ? 0 : prof.cc.optInt("mtu", 0);
                if (mtu > 0) {
                    ccItem(items, "default_mtu_int", "i", mtu,
                            ccv == null ? 0 : ccv.optInt("default_mtu_int", 0),
                            high, registered);
                }
                JSONObject generic = CarrierDb.generic();
                if (generic != null) {
                    // Vendor-neutral templates only; fill empty values, and
                    // override only when IMS is on but not registered.
                    ccItem(items, "ims_user_agent_string", "s",
                            generic.optString("userAgent"),
                            ccv == null ? "" : ccv.optString("ims_user_agent_string"),
                            false, registered);
                    JSONObject sip = generic.optJSONObject("sip");
                    if (sip != null) {
                        ccItem(items, "sip_timer_t1_millis_int", "i",
                                sip.optInt("t1Ms"),
                                ccv == null ? 0 : ccv.optInt("sip_timer_t1_millis_int"),
                                false, registered);
                        ccItem(items, "sip_timer_t2_millis_int", "i",
                                sip.optInt("t2Ms"),
                                ccv == null ? 0 : ccv.optInt("sip_timer_t2_millis_int"),
                                false, registered);
                    }
                }
            }

            int missing = 0, overrides = 0;
            StringBuilder hash = new StringBuilder(match.kind);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if ("override".equals(it.optString("action"))) overrides++;
                else missing++;
                hash.append('|').append(it.optString("id"))
                        .append(':').append(it.optString("action"));
            }
            out.put("items", items);
            out.put("missing", missing);
            out.put("overrides", overrides);
            out.put("hash", Integer.toHexString(hash.toString().hashCode()));
        } catch (Exception e) {
            try {
                out.put("items", items);
                out.put("missing", 0);
                out.put("overrides", 0);
                out.put("hash", "error");
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void apnItem(JSONArray items, CarrierDb.Profile prof,
                                String mcc, String mnc, String type,
                                Set<String> existingTypes,
                                java.util.Map<String, String> existingApn,
                                boolean allowOverride, boolean registered)
            throws Exception {
        JSONArray row = null;
        for (int i = 0; i < prof.apns.length(); i++) {
            JSONArray r = prof.apns.optJSONArray(i);
            if (r == null || r.length() < 3) continue;
            for (String t : r.optString(2).split(",")) {
                if (t.trim().equals(type)) { row = r; break; }
            }
            if (row != null) break;
        }
        if (row == null || row.optString(1).isEmpty()) return;
        String wantApn = row.optString(1);
        if (!existingTypes.contains(type)) {
            items.put(new JSONObject()
                    .put("id", "apn:" + type).put("kind", "apn")
                    .put("action", "fill").put("type", type)
                    .put("mcc", mcc).put("mnc", mnc).put("row", row)
                    .put("orig", ""));
        } else if (allowOverride && !registered
                && !wantApn.equalsIgnoreCase(existingApn.getOrDefault(type, ""))) {
            // Factory APN differs and the feature is on but IMS never
            // registered: treat factory data as outdated, override first
            // (insert ours alongside; original is never deleted), snapshot
            // the factory value, observation decides whether it stays.
            items.put(new JSONObject()
                    .put("id", "apn:" + type).put("kind", "apn")
                    .put("action", "override").put("type", type)
                    .put("mcc", mcc).put("mnc", mnc).put("row", row)
                    .put("orig", existingApn.getOrDefault(type, "")));
        }
    }

    private static void ccItem(JSONArray items, String key, String ccType,
                               Object want, Object current,
                               boolean allowOverride, boolean registered)
            throws Exception {
        boolean empty = current == null
                || (current instanceof Number && ((Number) current).intValue() == 0)
                || (current instanceof String && ((String) current).isEmpty());
        boolean same = String.valueOf(want).equals(String.valueOf(current));
        if (same) return;
        if (empty) {
            items.put(new JSONObject()
                    .put("id", "cc:" + key).put("kind", "cc")
                    .put("action", "fill").put("key", key)
                    .put("ccType", ccType).put("ccValue", want)
                    .put("orig", current == null ? "" : current));
        } else if (allowOverride && !registered) {
            items.put(new JSONObject()
                    .put("id", "cc:" + key).put("kind", "cc")
                    .put("action", "override").put("key", key)
                    .put("ccType", ccType).put("ccValue", want)
                    .put("orig", current));
        }
    }

    // ---- observation verdicts ----

    public static boolean isObserving(JSONObject state) {
        return STATE_OBSERVING.equals(state.optString("state"));
    }

    public static boolean anyObserving(Context ctx) {
        JSONObject all = loadAll(ctx);
        java.util.Iterator<String> keys = all.keys();
        while (keys.hasNext()) {
            JSONObject s = all.optJSONObject(keys.next());
            if (s != null && (isObserving(s) || s.optBoolean("pendingRollback"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Expiry verdict from silent samples: unstable (frequent registration
     * drops or mostly unregistered) rolls back, otherwise the override is
     * confirmed. Returns "verified", "rollback", or null if not expired.
     */
    public static String expiryVerdict(Context ctx, JSONObject state) {
        if (!isObserving(state)) return null;
        long appliedAt = state.optLong("appliedAt", 0);
        boolean timeUp = appliedAt > 0
                && System.currentTimeMillis() - appliedAt >= OBSERVE_MS;
        boolean rebooted = state.optInt("bootCount", -2) != bootCount(ctx)
                && bootCount(ctx) >= 0;
        if (!timeUp && !rebooted) return null;
        return unstable(state) ? "rollback" : "verified";
    }

    public static boolean unstable(JSONObject state) {
        int drops = state.optInt("drops", 0);
        int samples = state.optInt("samples", 0);
        int regSamples = state.optInt("regSamples", 0);
        if (drops >= MAX_DROPS) return true;
        return samples >= 6 && regSamples * 2 < samples;
    }
}

package io.github.xin0aini.pixelimsnext;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * Built-in global carrier profile database (phase 1: match + display only,
 * nothing is written to the device).
 *
 * Data: AOSP apns-full-conf.xml + CarrierConfig assets + MccTable
 * (Apache-2.0, see NOTICE.md), embedded base64-gzipped in CarrierDbData,
 * plus a GSMA TS.32 generic fallback profile and vendor-neutral
 * User-Agent / EVS templates. Matching logic is written from scratch:
 * MCC/MNC exact, then MVNO rules (SPN / GID1 / IMSI prefix / ICCID prefix,
 * the same rule kinds AOSP APN entries carry), then carrier_id.
 */
public final class CarrierDb {

    public static final class Profile {
        public String mccMnc = "";
        public String name = "";
        public String countryIso = "";
        public String flags = ""; // i=ims x=xcap m=mms d=internet u=dun APN present
        public String mvnoType = "";
        public String mvnoData = "";
        public int carrierId = -1;
        public JSONObject cc; // CarrierConfig capability booleans, may be null
        public JSONArray apns = new JSONArray();

        public String displayName(String fallback) {
            if (!name.isEmpty()) return name;
            if (fallback != null && !fallback.isEmpty()) return fallback;
            return mccMnc.isEmpty() ? "?" : mccMnc;
        }

        public String countryName() {
            if (countryIso.isEmpty()) return "";
            String n = new Locale("", countryIso.toUpperCase(Locale.ROOT))
                    .getDisplayCountry(Locale.getDefault());
            return n == null ? countryIso.toUpperCase(Locale.ROOT) : n;
        }

        /** First APN string whose type list contains the given type, or "". */
        public String apnFor(String type) {
            for (int i = 0; i < apns.length(); i++) {
                JSONArray row = apns.optJSONArray(i);
                if (row == null || row.length() < 3) continue;
                for (String t : row.optString(2).split(",")) {
                    if (t.trim().equals(type)) return row.optString(1);
                }
            }
            return "";
        }

        public boolean ccBool(String key) {
            return cc != null && cc.optBoolean(key, false);
        }
    }

    public static final class Match {
        public Profile profile;      // null => generic fallback
        public String kind = "generic"; // mvno | exact | carrierId | mccMnc | generic
        public int candidates;
    }

    private static volatile List<Profile> profiles;
    private static volatile JSONObject generic;
    private static volatile String source = "";

    private CarrierDb() {
    }

    public static synchronized void ensureLoaded(Context ctx) {
        if (profiles != null) return;
        List<Profile> out = new ArrayList<>();
        try (InputStream in = new java.io.ByteArrayInputStream(
                     java.util.Base64.getDecoder().decode(CarrierDbData.base64Gzip()));
             GZIPInputStream gz = new GZIPInputStream(in)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = gz.read(chunk)) > 0) buf.write(chunk, 0, n);
            JSONObject root = new JSONObject(
                    new String(buf.toByteArray(), StandardCharsets.UTF_8));
            source = root.optString("src");
            generic = root.optJSONObject("generic");
            JSONArray arr = root.optJSONArray("profiles");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Profile p = new Profile();
                    p.mccMnc = o.optString("m");
                    p.name = o.optString("n");
                    p.countryIso = o.optString("c");
                    p.flags = o.optString("f");
                    JSONArray mv = o.optJSONArray("mv");
                    if (mv != null && mv.length() == 2) {
                        p.mvnoType = mv.optString(0);
                        p.mvnoData = mv.optString(1);
                    }
                    p.carrierId = o.optInt("cid", -1);
                    p.cc = o.optJSONObject("cc");
                    JSONArray a = o.optJSONArray("apns");
                    if (a == null) a = o.optJSONArray("a");
                    if (a != null) p.apns = a;
                    out.add(p);
                }
            }
        } catch (Throwable ignored) {
            // Display-only feature: an unreadable database degrades to the
            // generic fallback instead of breaking the SIM page.
        }
        profiles = out;
    }

    public static int size(Context ctx) {
        ensureLoaded(ctx);
        return profiles.size();
    }

    public static String source() {
        return source;
    }

    public static JSONObject generic() {
        return generic;
    }

    /**
     * Match a SIM to a profile. Priority: MVNO rule hit on the exact
     * MCC/MNC, exact MCC/MNC without a rule, carrier_id, then any profile
     * on the same MCC/MNC (rule mismatch, still shown as a candidate).
     * Returns kind=generic with profile=null when nothing matches.
     */
    public static Match match(Context ctx, String mccMnc, String spn, String gid1,
                              String imsiPrefix, String iccidPrefix, int carrierId) {
        ensureLoaded(ctx);
        Match best = new Match();
        int bestScore = 0;
        for (Profile p : profiles) {
            int score = 0;
            String kind = null;
            boolean samePlmn = !mccMnc.isEmpty() && mccMnc.equals(p.mccMnc);
            if (samePlmn && !p.mvnoType.isEmpty()) {
                if (mvnoHit(p, spn, gid1, imsiPrefix, iccidPrefix)) {
                    score = 100;
                    kind = "mvno";
                } else {
                    score = 40;
                    kind = "mccMnc";
                }
            } else if (samePlmn) {
                score = 80;
                kind = "exact";
            }
            if (carrierId > 0 && p.carrierId == carrierId
                    && (p.mccMnc.isEmpty() || samePlmn) && score < 90) {
                // A carrier_id hit identifies the MVNO brand (e.g. Red Pocket
                // on AT&T) but carries no APNs, so an exact PLMN profile with
                // APNs stays preferable for display; keep score below mvno.
                score = Math.max(score, p.apns.length() > 0 ? 90 : 60);
                if (score >= 60 && !"mvno".equals(kind)) kind = "carrierId";
            }
            if (score > 0) {
                best.candidates++;
                if (score > bestScore) {
                    bestScore = score;
                    best.profile = p;
                    best.kind = kind;
                }
            }
        }
        if (best.profile == null) best.kind = "generic";
        return best;
    }

    private static boolean mvnoHit(Profile p, String spn, String gid1,
                                   String imsiPrefix, String iccidPrefix) {
        String data = p.mvnoData == null ? "" : p.mvnoData.trim();
        if (data.isEmpty()) return false;
        switch (p.mvnoType) {
            case "spn":
                return spn != null && data.equalsIgnoreCase(spn.trim());
            case "gid":
                return gid1 != null && gid1.trim().toUpperCase(Locale.ROOT)
                        .startsWith(data.toUpperCase(Locale.ROOT));
            case "imsi":
                return imsiPrefix != null && imsiPrefix.startsWith(data);
            case "iccid":
                return iccidPrefix != null && iccidPrefix.startsWith(data);
            default:
                return false;
        }
    }
}

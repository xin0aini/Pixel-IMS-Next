package io.github.xin0aini.pixelimsnext;

import android.annotation.TargetApi;
import androidx.activity.ComponentActivity;
import android.app.AlertDialog;
import android.app.LocaleManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.LocaleList;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.RippleDrawable;
import android.provider.Settings;
import android.widget.FrameLayout;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import rikka.shizuku.Shizuku;

public class MainActivity extends ComponentActivity {
    public final Object uiState = ComposeUi.createState();

    private static final int SHIZUKU_REQUEST = 1;
    private static final long POLL_MS = 5000;
    private static final String IWLAN = PrivService.IWLAN;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService statusExecutor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout content;
    private TextView shizukuBadge;
    private final List<TextView> tabViews = new ArrayList<>();
    private int selectedTab;
    private LinearLayout tabBar;
    private int simCount;
    private boolean animateEntrance = true;
    private android.animation.ObjectAnimator breathing;
    private boolean autoApplyPending;
    private boolean autoAppliedThisSession;
    private volatile boolean settingsRunning;
    private final java.util.concurrent.atomic.AtomicInteger opsInFlight =
            new java.util.concurrent.atomic.AtomicInteger();
    // Generation per switch key, so a slow earlier operation cannot
    // clear the pending state of a newer toggle of the same switch.
    private final java.util.Map<String, Long> pendingGen =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong pendingSeq =
            new java.util.concurrent.atomic.AtomicLong();
    private TextView logView;
    private final StringBuilder logBuffer = new StringBuilder();
    private String carrierCsv = "";
    private IPrivService service;
    private boolean resumed;
    private String lastStatus;
    private final java.util.Map<Integer, String> lastPdnDiag = new java.util.HashMap<>();
    private volatile JSONObject lastStatusJson;

    private final Shizuku.UserServiceArgs serviceArgs = new Shizuku.UserServiceArgs(
            new ComponentName(BuildConfig.APPLICATION_ID, PrivService.class.getName()))
            .daemon(false)
            .processNameSuffix("priv")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE);

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder == null || !binder.pingBinder()) return;
            service = IPrivService.Stub.asInterface(binder);
            updateShizukuCard();
            if (prefs().getBoolean("autoApply", false) && !autoAppliedThisSession
                    && prefs().contains("lastSettings")
                    && prefs().getInt("lastAutoApplyBoot", -1) != bootCount()) {
                // Only on the first app open after a reboot: overrides are
                // session-only and lost on reboot, but within one boot the
                // settings are already in effect.
                autoApplyPending = true;
            }
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            if (!isDestroyed()) main.postDelayed(MainActivity.this::connectShizuku, 1000);
        }
    };

    private final Shizuku.OnBinderReceivedListener binderReceived = this::connectShizuku;
    private final Shizuku.OnRequestPermissionResultListener permissionResult =
            (requestCode, grantResult) -> {
                updateShizukuCard();
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    connectShizuku();
                } else {
                    showMessage(getString(R.string.shizuku_denied));
                }
            };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (resumed) main.postDelayed(this, POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getActionBar() != null) getActionBar().hide();
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        getWindow().getInsetsController().setSystemBarsAppearance(
                night ? 0 : android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        ComposeUi.setSplash(uiState, savedInstanceState == null && animEnabled());
        ComposeUi.setThemeId(uiState, theme());
        ComposeUi.setMessage(uiState, getString(R.string.shizuku_connecting));
        ComposeUi.setAppContent(this);
        Shizuku.addRequestPermissionResultListener(permissionResult);
        Shizuku.addBinderReceivedListenerSticky(binderReceived);
        if (prefs().getBoolean("autoUpdate", true)) checkForUpdate(false);
        String fillLog = CarrierFill.drainLog(this);
        if (!fillLog.isEmpty()) appendLog(fillLog);
        CarrierWatchService.startIfNeeded(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        updateShizukuCard();
        if (service == null) connectShizuku();
        main.post(poll);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceived);
        Shizuku.removeRequestPermissionResultListener(permissionResult);
        // Only unbind; don't remove the service. Switching language recreates this activity, and
        // removing would kill the service the new activity has just bound. The service is not a
        // daemon, so it still exits together with the app process.
        try {
            Shizuku.unbindUserService(serviceArgs, connection, false);
        } catch (Throwable ignored) {
        }
        executor.shutdownNow();
        statusExecutor.shutdownNow();
        super.onDestroy();
    }

    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";

    private boolean shizukuInstalled() {
        try {
            getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void connectShizuku() {
        updateShizukuCard();
        if (!Shizuku.pingBinder()) {
            showMessage(getString(R.string.shizuku_not_running));
            return;
        }
        if (Shizuku.isPreV11() || Shizuku.getVersion() < 10) {
            showMessage(getString(R.string.shizuku_too_old));
            return;
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(SHIZUKU_REQUEST);
            return;
        }
        Shizuku.bindUserService(serviceArgs, connection);
    }

    /** Compact Shizuku badge beside the title; tap runs the needed activation step. */
    private void updateShizukuCard() {
        main.post(() -> {
            boolean installed = shizukuInstalled();
            boolean running = installed && Shizuku.pingBinder();
            boolean granted = running
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            boolean ready = granted && service != null;
            int stateRes = !installed ? R.string.shizuku_state_missing
                    : !running ? R.string.shizuku_state_stopped
                    : !granted ? R.string.shizuku_state_unauthorized
                    : R.string.shizuku_state_ready;
            ComposeUi.setShizuku(uiState, getString(stateRes), ready || granted);
        });
    }

    private void shizukuAction() {
        if (!shizukuInstalled()) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=" + SHIZUKU_PACKAGE)));
            } catch (Exception e) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                        "https://play.google.com/store/apps/details?id=" + SHIZUKU_PACKAGE)));
            }
        } else if (!Shizuku.pingBinder()) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE);
            if (launch != null) startActivity(launch);
        } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(SHIZUKU_REQUEST);
        }
    }

    // ---- service calls ----

    private interface ServiceCall {
        String call(IPrivService s) throws Exception;
    }

    private void run(ServiceCall call) {
        run(null, false, call);
    }

    /**
     * Runs a switch operation with optimistic UI state: the switch shows
     * the desired value from the tap until the operation resolves. Only
     * a failure (exception, error event, unverified read-back, rejected
     * write) clears pending and lets the switch rebound to the status
     * value; on success pending stays until a status refresh confirms
     * the desired value (ComposeUi clears it then), so polls and
     * transient read-backs during the operation cannot rebound it.
     */
    private void run(String pendingKey, boolean desired, ServiceCall call) {
        final long gen = pendingKey == null ? 0 : pendingSeq.incrementAndGet();
        if (pendingKey != null) {
            pendingGen.put(pendingKey, gen);
            ComposeUi.setPending(uiState, pendingKey, desired);
        }
        IPrivService s = service;
        if (s == null) {
            clearPendingIfCurrent(pendingKey, gen);
            appendLog(getString(R.string.service_not_connected));
            connectShizuku();
            return;
        }
        appendLog(getString(R.string.running));
        opsInFlight.incrementAndGet();
        executor.execute(() -> {
            String log;
            boolean ok;
            try {
                JSONArray events = new JSONArray(call.call(s));
                ok = eventsOk(events);
                log = formatEvents(events);
            } catch (Exception e) {
                ok = false;
                log = getString(R.string.failed, e.toString());
            }
            String finalLog = log;
            boolean finalOk = ok;
            opsInFlight.decrementAndGet();
            main.post(() -> {
                if (!finalOk) clearPendingIfCurrent(pendingKey, gen);
                appendLog(finalLog);
                lastStatus = null;
                refresh();
            });
        });
    }

    private void clearPendingIfCurrent(String key, long gen) {
        if (key == null) return;
        if (pendingGen.remove(key, gen)) ComposeUi.clearPending(uiState, key);
    }

    private void clearAllPending() {
        pendingGen.clear();
        ComposeUi.clearAllPending(uiState);
    }

    /** Success = no error event, no unverified read-back, no rejected write. */
    private static boolean eventsOk(JSONArray events) {
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            if (e.has("error") && !e.isNull("error")) return false;
            if (e.has("verified") && !e.optBoolean("verified", true)) return false;
            if (e.has("ok") && !e.optBoolean("ok", true)) return false;
        }
        return true;
    }

    /** Appends to the log tab; operations never clear previous entries. */
    private void appendLog(String entry) {
        if (entry == null || entry.isEmpty()) return;
        String time = new java.text.SimpleDateFormat("HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date());
        if (logBuffer.length() > 0) logBuffer.append("\n");
        logBuffer.append("[").append(time).append("] ").append(entry);
        if (logBuffer.length() > 30000) {
            logBuffer.delete(0, logBuffer.length() - 30000);
        }
        String snapshot = logBuffer.toString();
        main.post(() -> ComposeUi.setLog(uiState, snapshot));
    }

    /** Turns the service's JSON events into localized log lines. */
    private String formatEvents(JSONArray events) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            String op = e.optString("op");
            String error = e.optString("error", null);
            String line;
            switch (op) {
                case "autoDataSwitch":
                case "imsFeatures": {
                    String sim = simName(e.optInt("subId"));
                    if (error != null) {
                        line = getString(R.string.log_setting_failed, sim, error);
                    } else {
                        line = getString(R.string.log_ims_features, sim,
                                e.optInt("count"));
                    }
                    break;
                }
                case "networkBlock": {
                    String sim = simName(e.optInt("subId"));
                    boolean on = e.optBoolean("enabled");
                    if (error != null) {
                        line = getString(R.string.log_setting_failed, sim, error)
                                + (e.has("scanInfo") ? " [" + e.optString("scanInfo") + "]" : "");
                    } else {
                        line = on ? getString(R.string.log_network_block_on, sim,
                                        e.optString("plmn"))
                                        + (e.has("scanInfo")
                                                ? " [" + e.optString("scanInfo") + "]" : "")
                                : getString(R.string.log_network_block_off, sim);
                    }
                    break;
                }
                case "crossSim": {
                    String sim = simName(e.optInt("subId"));
                    boolean on = e.optBoolean("enabled");
                    if (error != null) {
                        line = getString(R.string.log_setting_failed, sim, error);
                    } else if (op.equals("autoDataSwitch")) {
                        line = getString(on ? R.string.log_auto_switch_on : R.string.log_auto_switch_off, sim);
                    } else {
                        line = getString(on ? R.string.log_cross_sim_on : R.string.log_cross_sim_off, sim);
                    }
                    break;
                }
                case "kick": {
                    JSONArray subs = e.optJSONArray("subs");
                    if (error != null) {
                        line = getString(R.string.log_kick_failed, error);
                    } else if (subs == null || subs.length() == 0) {
                        line = getString(R.string.log_kick_none);
                    } else {
                        List<String> names = new ArrayList<>();
                        for (int j = 0; j < subs.length(); j++) names.add(simName(subs.optInt(j)));
                        line = getString(R.string.log_kick, String.join(", ", names));
                    }
                    break;
                }
                case "carrierFillApn":
                case "carrierFillCc":
                case "carrierFillOverride":
                case "carrierFillRollbackApn":
                case "carrierFillRollbackCc":
                case "carrierFill":
                case "carrierFillRollback": {
                    String sim = simName(e.optInt("subId"));
                    if ("apnWriteFailed".equals(error)) {
                        String detail = e.optString("detail");
                        line = getString(R.string.log_carrier_fill_apn_failed, sim)
                                + (detail.isEmpty() ? "" : " [" + detail + "]");
                    } else if (error != null) {
                        line = getString(R.string.log_carrier_fill, sim, error);
                    } else {
                        line = getString(R.string.log_carrier_fill, sim,
                                op + " " + e.optString("id") + " "
                                        + e.optString("action"));
                    }
                    break;
                }
                case "carrierList":
                    line = error != null ? getString(R.string.failed, error)
                            : getString(R.string.log_carrier_list, e.optString("packages"));
                    break;
                case "iwlanExcluded":
                    if (error != null) {
                        line = getString(R.string.log_iwlan_failed, error);
                    } else if (!e.optBoolean("ok")) {
                        line = getString(R.string.log_iwlan_rejected);
                    } else {
                        line = getString(e.optBoolean("excluded")
                                ? R.string.log_iwlan_added : R.string.log_iwlan_removed);
                    }
                    break;
                case "wfc":
                case "wfcRoaming": {
                    String sim = simName(e.optInt("subId"));
                    boolean on = e.optBoolean("enabled");
                    if (error != null) {
                        line = getString(R.string.log_setting_failed, sim, error);
                    } else if (!e.optBoolean("verified", true)) {
                        line = getString(R.string.log_wfc_unverified, sim);
                    } else if (op.equals("wfc")) {
                        line = getString(on ? R.string.log_wfc_on : R.string.log_wfc_off, sim);
                    } else {
                        line = getString(on ? R.string.log_wfc_roaming_on
                                : R.string.log_wfc_roaming_off, sim);
                    }
                    break;
                }
                case "imsFeature": {
                    String sim = simName(e.optInt("subId"));
                    String feat = featureLabel(e.optString("feature"));
                    boolean on = e.optBoolean("enabled");
                    if (error != null) {
                        line = getString(R.string.log_setting_failed, sim + " " + feat, error);
                    } else if (!e.optBoolean("verified", true)) {
                        line = getString(R.string.log_feature_unverified, sim, feat);
                    } else {
                        line = getString(on ? R.string.log_feature_on
                                : R.string.log_feature_off, sim, feat);
                    }
                    break;
                }
                case "resetImsFeatures":
                    line = error != null
                            ? getString(R.string.log_setting_failed,
                                    simName(e.optInt("subId")), error)
                            : getString(R.string.log_reset_features, simName(e.optInt("subId")));
                    break;
                case "captivePortalPreset":
                    line = getString(R.string.log_captive_preset,
                            CaptivePresets.NAMES[CaptivePresets.indexOf(
                                    e.optString("preset"))]);
                    break;
                case "captivePortalFix":
                    line = getString(e.optBoolean("enabled")
                            ? R.string.log_captive_on : R.string.log_captive_off);
                    break;
                case "readSims":
                    line = getString(R.string.log_read_sims_failed, error);
                    break;
                default:
                    line = e.toString();
            }
            b.append(line).append('\n');
        }
        // Collapse consecutive identical lines (e.g. the same error for every feature).
        String[] lines = b.toString().trim().split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            int count = 1;
            while (i + count < lines.length && lines[i + count].equals(lines[i])) count++;
            out.append(lines[i]);
            if (count > 1) out.append(" ×").append(count);
            out.append('\n');
            i += count - 1;
        }
        return out.toString().trim();
    }

    private String simName(int subId) {
        JSONArray subs = lastStatusJson == null ? null : lastStatusJson.optJSONArray("subs");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o != null && o.optInt("subId") == subId) return o.optString("name");
        }
        return "subId " + subId;
    }

    private void refresh() {
        IPrivService s = service;
        if (s == null) return;
        statusExecutor.execute(() -> {
            String raw;
            JSONObject status;
            try {
                raw = s.getStatus();
                status = new JSONObject(raw);
            } catch (Exception e) {
                main.post(() -> showMessage(getString(R.string.status_failed, e.toString())));
                return;
            }
            main.post(() -> {
                if (raw.equals(lastStatus)) return;
                lastStatus = raw;
                logPdnDiagnosisChanges(status);
                render(status);
            });
        });
    }

    // ---- view helpers ----

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    // Theme palettes: {bg, card, accent, accentBg(row), switchTrackOn, switchTrackOff}
    private static final String[][] THEMES = {
            {"monet", "莫奈取色", "Monet"},
            {"pinkblue", "粉蓝白瓷", "Pink & Blue Porcelain"},
            {"coral", "珊瑚暖瓷", "Coral Porcelain"},
            {"mint", "薄荷青", "Mint"},
            {"lavender", "雾紫", "Lavender"},
            {"ocean", "深海蓝", "Ocean Blue"},
    };
    private static final int[][][] PALETTES = {
            null, // monet: dynamic
            {{0xFFF5F7, 0xFFFFFF, 0xF2789F, 0xFDE0EA, 0x3E9BE0, 0xE3D8DC},
             {0x241A1E, 0x32242A, 0xF49AB8, 0x45303A, 0x6FC0F2, 0x4A3A41}},
            {{0xF7F1EE, 0xFFFDFB, 0xE5483F, 0xFBE7E2, 0xE5483F, 0xD8C9C2},
             {0x171210, 0x241B17, 0xFF7A6B, 0x3A2620, 0xFF7A6B, 0x4A3830}},
            {{0xEFFAF4, 0xFFFFFF, 0x159A6C, 0xD9F2E4, 0x159A6C, 0xCFE0D6},
             {0x101B16, 0x1A2921, 0x4CC79A, 0x22392D, 0x4CC79A, 0x35473C}},
            {{0xF6F2FC, 0xFFFFFF, 0x7C5CD6, 0xE9E0FA, 0x7C5CD6, 0xDCD2EC},
             {0x171221, 0x241B33, 0xA98BF0, 0x322647, 0xA98BF0, 0x413457}},
            {{0xEFF6FC, 0xFFFFFF, 0x1478C8, 0xD9EBFA, 0x1478C8, 0xCBDCEA},
             {0x0E1822, 0x182635, 0x5FAEE8, 0x20384C, 0x5FAEE8, 0x2E4256}},
    };

    private String theme() {
        return prefs().getString("theme", "pinkblue");
    }

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private int color(int id) {
        int idx = 1;
        for (int i = 0; i < THEMES.length; i++) {
            if (THEMES[i][0].equals(theme())) idx = i;
        }
        boolean night = isNight();
        if (idx > 0) {
            int[] pal = PALETTES[idx][night ? 1 : 0];
            if (id == R.color.bg) return 0xFF000000 | pal[0];
            if (id == R.color.card) return 0xFF000000 | pal[1];
            if (id == R.color.accent) return 0xFF000000 | pal[2];
            if (id == R.color.accent_bg) return 0xFF000000 | pal[3];
            if (id == R.color.ok_track) return 0xFF000000 | pal[4];
            if (id == R.color.switch_track_off) return 0xFF000000 | pal[5];
            if (id == R.color.divider) return 0xFF000000 | pal[3];
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Monet dynamic color from the wallpaper palette; vivid track.
            if (id == R.color.accent) return getColor(night
                    ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600);
            if (id == R.color.accent_bg) return getColor(night
                    ? android.R.color.system_accent1_800 : android.R.color.system_accent1_100);
            if (id == R.color.bg) return getColor(night
                    ? android.R.color.system_neutral1_900 : android.R.color.system_neutral1_50);
            if (id == R.color.card) return getColor(night
                    ? android.R.color.system_neutral1_800 : android.R.color.system_neutral1_10);
            if (id == R.color.ok_track) return getColor(night
                    ? android.R.color.system_accent1_300 : android.R.color.system_accent1_600);
            if (id == R.color.switch_track_off) return getColor(night
                    ? android.R.color.system_neutral1_700 : android.R.color.system_neutral1_200);
        }
        return getColor(id);
    }

    private String themeLabel() {
        boolean zh = getResources().getConfiguration().getLocales().get(0)
                .getLanguage().startsWith("zh");
        for (String[] t : THEMES) if (t[0].equals(theme())) return zh ? t[1] : t[2];
        return THEMES[1][zh ? 1 : 2];
    }

    private void showThemeSheet() {
        android.app.Dialog dialog = new android.app.Dialog(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(rounded(color(R.color.bg), 28));
        sheet.setPadding(dp(20), dp(12), dp(20), dp(24));
        TextView handle = text("—", 14, R.color.subtext, true);
        handle.setGravity(Gravity.CENTER);
        sheet.addView(handle);
        TextView title = text(getString(R.string.theme), 18, R.color.text, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(4), 0, dp(14));
        sheet.addView(title);
        boolean zh = getResources().getConfiguration().getLocales().get(0)
                .getLanguage().startsWith("zh");
        for (int i = 0; i < THEMES.length; i += 2) {
            LinearLayout gridRow = new LinearLayout(this);
            for (int j = i; j < Math.min(i + 2, THEMES.length); j++) {
                final int idx = j;
                boolean selected = THEMES[j][0].equals(theme());
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(rounded(color(selected
                        ? R.color.accent_bg : R.color.card), 20));
                tile.setPadding(dp(16), dp(14), dp(16), dp(14));
                LinearLayout swatches = new LinearLayout(this);
                int[] cols = idx == 0
                        ? new int[]{0xF2B8C6, 0xA8C8EC, 0xB8E0C8}
                        : new int[]{PALETTES[idx][0][3], PALETTES[idx][0][4], PALETTES[idx][0][2]};
                for (int c : cols) {
                    TextView dot = text("", 10, R.color.text, false);
                    GradientDrawable d = new GradientDrawable();
                    d.setShape(GradientDrawable.OVAL);
                    d.setColor(0xFF000000 | c);
                    dot.setBackground(d);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(22), dp(22));
                    dlp.rightMargin = dp(6);
                    dot.setLayoutParams(dlp);
                    swatches.addView(dot);
                }
                tile.addView(swatches);
                LinearLayout bottom = new LinearLayout(this);
                bottom.setPadding(0, dp(12), 0, 0);
                bottom.addView(text(zh ? THEMES[j][1] : THEMES[j][2], 15, R.color.text, selected),
                        new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                if (selected) bottom.addView(text("✓", 16, R.color.accent, true));
                tile.addView(bottom);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                tlp.setMargins(dp(4), dp(4), dp(4), dp(4));
                tile.setLayoutParams(tlp);
                pressAnim(tile);
                tile.setOnClickListener(v -> {
                    prefs().edit().putString("theme", THEMES[idx][0]).apply();
                    dialog.dismiss();
                    recreate();
                });
                gridRow.addView(tile);
            }
            sheet.addView(gridRow);
        }
        dialog.setContentView(sheet);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
        }
        sheetIn(dialog, sheet);
    }

    private GradientDrawable rounded(int fill, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** Aurora gradient used sparingly on the status banner (liquid-glass accent). */
    private GradientDrawable aurora(float radiusDp) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {color(R.color.aurora_a), color(R.color.aurora_b),
                        color(R.color.aurora_c)});
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private TextView text(CharSequence s, float sp, int colorId, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color(colorId));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout card(String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[] {color(R.color.card), color(R.color.accent_bg)});
        cardBg.setCornerRadius(dp(28));
        cardBg.setStroke(dp(1), color(R.color.accent_bg));
        c.setBackground(cardBg);
        c.setElevation(dp(3));
        c.setPadding(dp(20), dp(18), dp(20), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        if (title != null) {
            TextView t = text(title, 17, R.color.text, true);
            t.setPadding(0, 0, 0, dp(8));
            c.addView(t);
        }
        return c;
    }

    private TextView badge(String s, boolean ok) {
        TextView t = text(s, 12, ok ? R.color.ok : R.color.bad, true);
        t.setBackground(rounded(color(ok ? R.color.ok_bg : R.color.bad_bg), 10));
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        return t;
    }

    /** A label on the left and a status badge on the right. */
    private View statusRow(String label, String value, boolean ok) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView l = text(label, 14, R.color.text, false);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(badge(value, ok));
        return row;
    }


    /** Vivid custom switch: on = light blue track, off = porcelain track. */
    private Switch styledSwitch() {
        Switch sw = new Switch(this);
        sw.setShowText(false);
        GradientDrawable trackOn = new GradientDrawable();
        trackOn.setColor(0xFF3E9BE0);
        trackOn.setCornerRadius(dp(16));
        GradientDrawable trackOff = new GradientDrawable();
        trackOff.setColor(color(R.color.switch_track_off));
        trackOff.setCornerRadius(dp(16));
        trackOff.setStroke(dp(1), color(R.color.accent_bg));
        android.graphics.drawable.StateListDrawable track =
                new android.graphics.drawable.StateListDrawable();
        track.addState(new int[] {android.R.attr.state_checked}, trackOn);
        track.addState(new int[] {}, trackOff);
        sw.setTrackDrawable(track);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(0xFFFFFFFF);
        thumb.setStroke(dp(1), 0xFFE3D8DC);
        thumb.setSize(dp(24), dp(24));
        sw.setThumbDrawable(thumb);
        sw.setSwitchMinWidth(dp(52));
        return sw;
    }

    private String iconFor(String label) {
        if (label == null) return "dot";
        String l = label.toLowerCase();
        if (l.contains("vpn") || l.contains("iwlan")) return "shield";
        if (l.contains("tiktok")) return "music";
        if (l.contains("更新") || l.contains("update")) return "download";
        if (l.contains("自动") || l.contains("auto")) return "spark";
        if (l.contains("基站") || l.contains("network block")) return "tower";
        if (l.contains("wi-fi") || l.contains("wifi") || l.contains("vowifi")) return "wifi";
        if (l.contains("volte") || l.contains("通话") || l.contains("calling")) return "phone";
        if (l.contains("5g") || l.contains("nr") || l.contains("lte")) return "signal";
        if (l.contains("apn")) return "globe";
        if (l.contains("跨") || l.contains("cross")) return "swap";
        return "dot";
    }

    /** Rounded white icon tile on the left of a row, as in the prototype. */
    private View iconBlock(String kind) {
        FrameLayout tile = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color(R.color.card));
        bg.setCornerRadius(dp(14));
        tile.setBackground(bg);
        tile.setElevation(dp(2));
        tile.addView(new IconView(this, kind, color(R.color.accent)),
                new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(44), dp(44));
        tile.setLayoutParams(lp);
        return tile;
    }

    /** Hand-drawn line icons (no emoji), stroke style. */
    private class IconView extends View {
        private final String kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(android.content.Context ctx, String kind, int col) {
            super(ctx);
            this.kind = kind;
            paint.setColor(col);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, u = Math.min(w, h) / 24f;
            paint.setStrokeWidth(2f * u);
            switch (kind) {
                case "orbit":
                    canvas.drawCircle(cx, cy, 3f * u, paint);
                    canvas.save();
                    canvas.rotate(-25, cx, cy);
                    canvas.drawOval(new RectF(cx - 10f * u, cy - 5f * u,
                            cx + 10f * u, cy + 5f * u), paint);
                    canvas.restore();
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx + 8f * u, cy - 5f * u, 2f * u, paint);
                    break;
                case "music":
                    canvas.drawLine(cx + 4f * u, cy - 8f * u, cx + 4f * u, cy + 5f * u, paint);
                    canvas.drawLine(cx + 4f * u, cy - 8f * u, cx - 4f * u, cy - 6f * u, paint);
                    canvas.drawLine(cx - 4f * u, cy - 6f * u, cx - 4f * u, cy + 7f * u, paint);
                    canvas.drawCircle(cx - 6f * u, cy + 7f * u, 2.6f * u, paint);
                    canvas.drawCircle(cx + 2f * u, cy + 5f * u, 2.6f * u, paint);
                    break;
                case "shield":
                    android.graphics.Path p = new android.graphics.Path();
                    p.moveTo(cx, cy - 9f * u);
                    p.lineTo(cx + 7f * u, cy - 6f * u);
                    p.lineTo(cx + 7f * u, cy + 1f * u);
                    p.quadTo(cx + 7f * u, cy + 7f * u, cx, cy + 10f * u);
                    p.quadTo(cx - 7f * u, cy + 7f * u, cx - 7f * u, cy + 1f * u);
                    p.lineTo(cx - 7f * u, cy - 6f * u);
                    p.close();
                    canvas.drawPath(p, paint);
                    canvas.drawLine(cx - 3f * u, cy, cx - 1f * u, cy + 3f * u, paint);
                    canvas.drawLine(cx - 1f * u, cy + 3f * u, cx + 4f * u, cy - 3f * u, paint);
                    break;
                case "download":
                    canvas.drawLine(cx, cy - 8f * u, cx, cy + 4f * u, paint);
                    canvas.drawLine(cx - 4f * u, cy, cx, cy + 5f * u, paint);
                    canvas.drawLine(cx + 4f * u, cy, cx, cy + 5f * u, paint);
                    canvas.drawLine(cx - 7f * u, cy + 9f * u, cx + 7f * u, cy + 9f * u, paint);
                    break;
                case "spark":
                    canvas.drawLine(cx, cy - 9f * u, cx, cy + 9f * u, paint);
                    canvas.drawLine(cx - 9f * u, cy, cx + 9f * u, cy, paint);
                    canvas.drawLine(cx - 6f * u, cy - 6f * u, cx + 6f * u, cy + 6f * u, paint);
                    canvas.drawLine(cx + 6f * u, cy - 6f * u, cx - 6f * u, cy + 6f * u, paint);
                    break;
                case "tower":
                    canvas.drawLine(cx, cy - 2f * u, cx - 6f * u, cy + 10f * u, paint);
                    canvas.drawLine(cx, cy - 2f * u, cx + 6f * u, cy + 10f * u, paint);
                    canvas.drawLine(cx - 4f * u, cy + 5f * u, cx + 4f * u, cy + 5f * u, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy - 5f * u, 2f * u, paint);
                    break;
                case "wifi":
                    for (int i = 1; i <= 3; i++) {
                        float r = i * 4.5f * u;
                        canvas.drawArc(new RectF(cx - r, cy + 6f * u - r,
                                cx + r, cy + 6f * u + r), 225, 90, false, paint);
                    }
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy + 7f * u, 1.8f * u, paint);
                    break;
                case "phone":
                    canvas.drawArc(new RectF(cx - 8f * u, cy - 8f * u,
                            cx + 8f * u, cy + 8f * u), 100, 140, false, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx - 7f * u, cy + 2f * u, 2.4f * u, paint);
                    canvas.drawCircle(cx + 2f * u, cy + 7f * u, 2.4f * u, paint);
                    break;
                case "signal":
                    for (int i = 0; i < 4; i++) {
                        float x = cx - 8f * u + i * 5f * u;
                        canvas.drawLine(x, cy + 8f * u, x, cy + 8f * u - (4 + i * 4) * u, paint);
                    }
                    break;
                case "globe":
                    canvas.drawCircle(cx, cy, 8f * u, paint);
                    canvas.drawOval(new RectF(cx - 4f * u, cy - 8f * u,
                            cx + 4f * u, cy + 8f * u), paint);
                    canvas.drawLine(cx - 8f * u, cy, cx + 8f * u, cy, paint);
                    break;
                case "swap":
                    canvas.drawLine(cx - 7f * u, cy - 4f * u, cx + 6f * u, cy - 4f * u, paint);
                    canvas.drawLine(cx + 2f * u, cy - 8f * u, cx + 7f * u, cy - 4f * u, paint);
                    canvas.drawLine(cx + 2f * u, cy, cx + 7f * u, cy - 4f * u, paint);
                    canvas.drawLine(cx + 7f * u, cy + 4f * u, cx - 6f * u, cy + 4f * u, paint);
                    canvas.drawLine(cx - 2f * u, cy, cx - 7f * u, cy + 4f * u, paint);
                    canvas.drawLine(cx - 2f * u, cy + 8f * u, cx - 7f * u, cy + 4f * u, paint);
                    break;
                default:
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy, 3f * u, paint);
                    break;
            }
        }
    }

    /** Wi-Fi arcs drawn on canvas (the emoji rendered as a box on device). */
    private class WifiView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        WifiView(android.content.Context ctx, int col) {
            super(ctx);
            paint.setColor(col);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f, base = getHeight() * 0.82f;
            float u = Math.min(getWidth(), getHeight()) / 24f;
            paint.setStrokeWidth(2.6f * u);
            for (int i = 1; i <= 3; i++) {
                float r = i * 5.5f * u;
                canvas.drawArc(new RectF(cx - r, base - r, cx + r, base + r),
                        225, 90, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, base, 2f * u, paint);
        }
    }

    private View switchRow(String label, String hint, boolean checked, SwitchAction action) {
        return switchRow(label, hint, checked, action, null);
    }

    private View switchRow(String label, String hint, boolean checked, SwitchAction action,
                           Consumer<Boolean> recorder) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(rounded(color(R.color.accent_bg), 20));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        row.setMinimumHeight(dp(56));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4);
        rowLp.bottomMargin = dp(4);
        row.setLayoutParams(rowLp);
        row.addView(iconBlock(iconFor(label)));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(12), 0, 0, 0);
        labels.addView(text(label, 15, R.color.text, false));
        if (hint != null) labels.addView(text(hint, 13, R.color.subtext, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = styledSwitch();
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, isChecked) -> {
            try {
                switchPulse(sw, row);
                if (recorder != null) recorder.accept(isChecked);
                run(s -> action.apply(s, isChecked));
            } catch (Throwable t) {
                appendLog(getString(R.string.failed, t.toString()));
            }
        });
        row.addView(sw);
        return row;
    }

    /** A switch that only changes local app state (no Shizuku call). */
    private View switchRowLocal(String label, String hint, boolean checked,
                                Consumer<Boolean> action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(rounded(color(R.color.accent_bg), 20));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        row.setMinimumHeight(dp(56));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4);
        rowLp.bottomMargin = dp(4);
        row.setLayoutParams(rowLp);
        row.addView(iconBlock(iconFor(label)));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(12), 0, 0, 0);
        labels.addView(text(label, 15, R.color.text, false));
        if (hint != null) labels.addView(text(hint, 13, R.color.subtext, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = styledSwitch();
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, isChecked) -> {
            try {
                switchPulse(sw, row);
                action.accept(isChecked);
            } catch (Throwable t) {
                appendLog(getString(R.string.failed, t.toString()));
            }
        });
        row.addView(sw);
        return row;
    }

    private interface SwitchAction {
        String apply(IPrivService s, boolean enabled) throws Exception;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(primary ? 0xFFFFFFFF : color(R.color.accent));
        if (primary) {
            GradientDrawable g = new GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[] {0xFFF2789F, 0xFFB388E8});
            g.setCornerRadius(dp(24));
            b.setBackground(g);
            b.setElevation(dp(4));
        } else {
            b.setBackground(rounded(color(R.color.accent_bg), 24));
        }
        pressAnim(b);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(color(R.color.divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        v.setLayoutParams(lp);
        return v;
    }

    private View sectionHeader(String title) {
        TextView t = text(title.toUpperCase(), 12, R.color.accent, true);
        t.setPadding(0, dp(12), 0, dp(2));
        return t;
    }

    private String featureLabel(String id) {
        int res;
        switch (id) {
            case "volte": res = R.string.feat_volte; break;
            case "vowifi": res = R.string.feat_vowifi; break;
            case "vonr": res = R.string.feat_vonr; break;
            case "vilte": res = R.string.feat_vilte; break;
            case "ut": res = R.string.feat_ut; break;
            case "crossSimCarrier": res = R.string.feat_crossSimCarrier; break;
            case "wfcRoamingCarrier": res = R.string.feat_wfcRoamingCarrier; break;
            case "ussdIms": res = R.string.feat_ussdIms; break;
            case "nrSa": res = R.string.feat_nrSa; break;
            case "nrSignalBars": res = R.string.feat_nrSignalBars; break;
            case "ltePlus": res = R.string.feat_ltePlus; break;
            case "apnEdit": res = R.string.feat_apnEdit; break;
            case "tiktokFix": res = R.string.feat_tiktokFix; break;
            default: return id;
        }
        return getString(res);
    }

    /** Plain-language explanation under every (mostly English-named) feature switch. */
    private String featureHint(String id) {
        int res;
        switch (id) {
            case "volte": res = R.string.feat_volte_hint; break;
            case "vowifi": res = R.string.feat_vowifi_hint; break;
            case "vonr": res = R.string.feat_vonr_hint; break;
            case "vilte": res = R.string.feat_vilte_hint; break;
            case "ut": res = R.string.feat_ut_hint; break;
            case "crossSimCarrier": res = R.string.feat_crossSimCarrier_hint; break;
            case "wfcRoamingCarrier": res = R.string.feat_wfcRoamingCarrier_hint; break;
            case "ussdIms": res = R.string.feat_ussdIms_hint; break;
            case "nrSa": res = R.string.feat_nrSa_hint; break;
            case "nrSignalBars": res = R.string.feat_nrSignalBars_hint; break;
            case "ltePlus": res = R.string.feat_ltePlus_hint; break;
            case "apnEdit": res = R.string.feat_apnEdit_hint; break;
            case "tiktokFix": res = R.string.feat_tiktokFix_hint; break;
            default: return null;
        }
        return getString(res);
    }

    /** Short display name for the green "active features" line. */
    private static String featureShortLabel(String id) {
        switch (id) {
            case "volte": return "VoLTE";
            case "vowifi": return "VoWiFi";
            case "vonr": return "VoNR";
            case "vilte": return "ViLTE";
            case "ut": return "UT";
            case "crossSimCarrier": return "Cross-SIM";
            case "wfcRoamingCarrier": return "WFC Roam";
            case "ussdIms": return "USSD";
            case "nrSa": return "5G SA";
            case "nrSignalBars": return "NR Bars";
            case "ltePlus": return "4G";
            case "apnEdit": return "APN";
            case "tiktokFix": return "TikTok";
            default: return id;
        }
    }


    // ---- animation helpers (140-240ms, transform/alpha only) ----
    private boolean animEnabled() {
        try {
            return Settings.Global.getFloat(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        } catch (Exception e) { return true; }
    }

    /** Press feedback: elastic scale + ripple foreground. */
    private void pressAnim(View v) {
        v.setForeground(new RippleDrawable(
                ColorStateList.valueOf(0x33F2789F), null, rounded(0xFFFFFFFF, 20)));
        v.setOnTouchListener((view, ev) -> {
            if (animEnabled()) {
                if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120)
                            .setInterpolator(new DecelerateInterpolator()).start();
                } else if (ev.getAction() == MotionEvent.ACTION_UP
                        || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(220)
                            .setInterpolator(new OvershootInterpolator(2.2f)).start();
                }
            }
            return false;
        });
    }

    private void switchPulse(View sw, View row) {
        if (!animEnabled()) return;
        sw.animate().scaleX(1.18f).scaleY(1.18f).setDuration(110)
                .withEndAction(() -> sw.animate().scaleX(1f).scaleY(1f)
                        .setDuration(200).setInterpolator(new OvershootInterpolator(2f)).start())
                .start();
        row.setAlpha(0.75f);
        row.animate().alpha(1f).setDuration(240).start();
    }

    private void animateCardsIn() {
        if (!animEnabled()) return;
        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            child.setAlpha(0f);
            child.setTranslationY(dp(26));
            child.animate().alpha(1f).translationY(0).setDuration(240)
                    .setStartDelay(i * 55L)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    private void sheetIn(android.app.Dialog dialog, View sheet) {
        dialog.show();
        if (animEnabled()) {
            sheet.setTranslationY(dp(320));
            sheet.setAlpha(0.4f);
            sheet.animate().translationY(0).alpha(1f).setDuration(240)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    /** Cold-start splash: aurora orbit ring spins up, title gathers, UI floats in. */
    private void showSplash() {
        if (!animEnabled()) return;
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xFF0B1026);
        SplashView art = new SplashView(this);
        overlay.addView(art, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView title = text(getString(R.string.app_name), 30, R.color.card, true);
        title.setTextColor(0xFFFFFFFF);
        title.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.CENTER;
        tlp.topMargin = dp(150);
        title.setLayoutParams(tlp);
        title.setAlpha(0f);
        overlay.addView(title);
        ViewGroup decor = (ViewGroup) getWindow().getDecorView();
        decor.addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        title.animate().alpha(1f).translationY(-dp(10)).setStartDelay(450)
                .setDuration(500).start();
        Runnable dismiss = () -> {
            if (overlay.getParent() == null) return;
            overlay.animate().alpha(0f).setDuration(240)
                    .withEndAction(() -> decor.removeView(overlay)).start();
        };
        overlay.setOnClickListener(v -> dismiss.run());
        main.postDelayed(dismiss, 1500);
    }

    private class SplashView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float angle;
        SplashView(android.content.Context ctx) { super(ctx); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f, cy = getHeight() / 2f - dp(40);
            float r = dp(64);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            int[] cols = {0xFF6FC0F2, 0xFFF49AB8, 0xFF8FE3C0, 0xFF6FC0F2};
            for (int i = 0; i < 3; i++) {
                paint.setColor(cols[i]);
                paint.setStrokeWidth(dp(5 - i));
                paint.setAlpha(230 - i * 60);
                canvas.drawArc(new RectF(cx - r - i * dp(10), cy - r - i * dp(10),
                        cx + r + i * dp(10), cy + r + i * dp(10)),
                        angle + i * 40, 250, false, paint);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            paint.setAlpha(255);
            double rad = Math.toRadians(angle - 45);
            canvas.drawCircle(cx + (float) Math.cos(rad) * r,
                    cy + (float) Math.sin(rad) * r, dp(7), paint);
            // handset dot center + gathering particles
            canvas.drawCircle(cx, cy, dp(10), paint);
            for (int i = 0; i < 18; i++) {
                double a = Math.toRadians(angle * 2 + i * 20);
                float pr = r + dp(34) - (angle % 60) / 60f * dp(20);
                paint.setColor(cols[i % 3]);
                paint.setAlpha(160);
                canvas.drawCircle(cx + (float) Math.cos(a) * pr,
                        cy + (float) Math.sin(a) * pr, dp(2), paint);
            }
            angle += 4f;
            if (angle < 420) postInvalidateDelayed(16);
        }
    }

    /** Wi-Fi arcs + signal bars + 4G/5G label group; bars light up in sequence. */
    private View signalGroup(JSONArray subs, boolean large) {
        String label = null;
        boolean wifi = false;
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o == null) continue;
            int tech = o.optInt("imsTech", -1);
            if (tech == 1 || tech == 2) wifi = true;
            if (tech == 3) label = "5G";
            else if (label == null && (tech == 0
                    || !o.optString("servingOperator").isEmpty())) label = "4G";
        }
        LinearLayout g = new LinearLayout(this);
        g.setGravity(Gravity.CENTER_VERTICAL | Gravity.BOTTOM);
        WifiView w = new WifiView(this, wifi ? 0xFF3E9BE0 : color(R.color.switch_track_off));
        g.addView(w, new LinearLayout.LayoutParams(dp(large ? 30 : 20), dp(large ? 24 : 16)));
        LinearLayout bars = new LinearLayout(this);
        bars.setGravity(Gravity.BOTTOM);
        bars.setPadding(dp(4), 0, dp(3), dp(2));
        for (int i = 0; i < 4; i++) {
            View bar = new View(this);
            bar.setBackground(rounded(color(label == null
                    ? R.color.switch_track_off : R.color.ok_track), 2));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    dp(large ? 5 : 4), dp((large ? 7 : 5) + i * (large ? 5 : 4)));
            blp.leftMargin = dp(2);
            bar.setLayoutParams(blp);
            if (animEnabled() && label != null) {
                bar.setAlpha(0.25f);
                bar.animate().alpha(1f).setDuration(160)
                        .setStartDelay(120L * i).start();
            }
            bars.addView(bar);
        }
        g.addView(bars);
        TextView t = text(label == null ? "—" : label, large ? 16 : 12,
                label == null ? R.color.subtext : R.color.accent, true);
        g.addView(t);
        return g;
    }

    // ---- layout ----

    /** High-density screens get wider margins so cards do not stretch edge to edge. */
    private int sidePadding() {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        return dp(dpi >= 480 ? 28 : dpi >= 400 ? 22 : 16);
    }

    private View buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.bg));
        int side = sidePadding();
        root.setPadding(side, dp(8), side, dp(10));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), dp(8), 0, dp(12));
        FrameLayout appIcon = new FrameLayout(this);
        GradientDrawable iconBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[] {0xFFF2789F, 0xFF7FB8E8});
        iconBg.setCornerRadius(dp(16));
        appIcon.setBackground(iconBg);
        appIcon.setElevation(dp(4));
        appIcon.addView(new IconView(this, "orbit", 0xFFFFFFFF),
                new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        iconLp.rightMargin = dp(12);
        header.addView(appIcon, iconLp);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text(getString(R.string.app_name), 30, R.color.text, true));
        shizukuBadge = badge("Shizuku", false);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = dp(10);
        shizukuBadge.setLayoutParams(badgeLp);
        shizukuBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        pressAnim(shizukuBadge);
        shizukuBadge.setOnClickListener(v -> shizukuAction());
        titleRow.addView(shizukuBadge);
        titles.addView(titleRow);
        titles.addView(text(getString(R.string.app_subtitle), 13, R.color.subtext, false));
        TextView themePill = text(getString(R.string.theme) + " · " + themeLabel() + "  ›",
                12, R.color.accent, true);
        themePill.setBackground(rounded(color(R.color.accent_bg), 14));
        themePill.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams themeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        themeLp.topMargin = dp(6);
        themePill.setLayoutParams(themeLp);
        pressAnim(themePill);
        themePill.setOnClickListener(v -> showThemeSheet());
        titles.addView(themePill);
        header.addView(titles,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            TextView language = text(getString(R.string.language), 14, R.color.accent, true);
            language.setPadding(dp(12), dp(12), dp(12), dp(12));
            language.setMinHeight(dp(48));
            language.setOnClickListener(this::showLanguageMenu);
            header.addView(language);
        }
        TextView refresh = text(getString(R.string.refresh), 14, R.color.accent, true);
        refresh.setPadding(dp(12), dp(12), dp(4), dp(12));
        refresh.setMinHeight(dp(48));
        refresh.setOnClickListener(v -> refresh());
        header.addView(refresh);
        root.addView(header);


        LinearLayout scrollContent = new LinearLayout(this);
        scrollContent.setOrientation(LinearLayout.VERTICAL);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scrollContent.addView(content);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(scrollContent);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        root.addView(buildTabBar());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            int pad = sidePadding();
            v.setPadding(pad + bars.left, dp(8) + bars.top,
                    pad + bars.right, dp(10) + bars.bottom);
            return WindowInsets.CONSUMED;
        });
        return root;
    }

    /** Bottom tab bar: Home / enabled SIMs by carrier name / Log. */
    private View buildTabBar() {
        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(rounded(color(R.color.card), 28));
        tabBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        tabBar.setLayoutParams(lp);
        rebuildTabs(null);
        return tabBar;
    }

    /** Tabs follow the enabled SIMs: one SIM = one card tab named after the carrier. */
    private void rebuildTabs(JSONArray subs) {
        if (tabBar == null) return;
        simCount = subs == null ? 0 : subs.length();
        if (selectedTab > simCount + 1) selectedTab = 0;
        java.util.List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.tab_home));
        for (int i = 0; i < simCount; i++) {
            JSONObject o = subs.optJSONObject(i);
            String name = o == null ? "" : o.optString("name");
            labels.add(name.isEmpty() ? getString(R.string.tab_sim, i + 1) : name);
        }
        labels.add(getString(R.string.tab_log));
        // Rebuild only when labels changed, to avoid flicker on status polls.
        if (tabViews.size() == labels.size()) {
            boolean same = true;
            for (int i = 0; i < labels.size(); i++) {
                if (!labels.get(i).contentEquals(tabViews.get(i).getText())) same = false;
            }
            if (same) { updateTabBar(); return; }
        }
        tabBar.removeAllViews();
        tabViews.clear();
        for (int i = 0; i < labels.size(); i++) {
            TextView tab = text(labels.get(i), 15, R.color.subtext, false);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(8), dp(10), dp(8), dp(10));
            tab.setMinHeight(dp(48));
            tab.setSingleLine(true);
            tab.setEllipsize(android.text.TextUtils.TruncateAt.END);
            final int index = i;
            pressAnim(tab);
            tab.setOnClickListener(v -> {
                if (selectedTab == index) return;
                int direction = index > selectedTab ? 1 : -1;
                selectedTab = index;
                animateEntrance = true;
                updateTabBar();
                updateShizukuCard();
                if (lastStatusJson != null && !lastStatusJson.has("error")) {
                    render(lastStatusJson);
                    if (animEnabled()) {
                        content.setTranslationX(direction * dp(56));
                        content.setRotationY(direction * -7f);
                        content.setAlpha(0f);
                        content.animate().translationX(0).rotationY(0).alpha(1f)
                                .setDuration(240)
                                .setInterpolator(new OvershootInterpolator(1.1f)).start();
                    }
                }
            });
            tabViews.add(tab);
            tabBar.addView(tab, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (animEnabled()) {
                tab.setAlpha(0f);
                tab.animate().alpha(1f).setDuration(200).start();
            }
        }
        updateTabBar();
    }

    private void updateTabBar() {
        for (int i = 0; i < tabViews.size(); i++) {
            TextView tab = tabViews.get(i);
            boolean selected = i == selectedTab;
            tab.setTextColor(color(selected ? R.color.card : R.color.subtext));
            tab.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tab.setBackground(selected ? rounded(color(R.color.accent), 22) : null);
        }
    }

    /**
     * Sets the per-app language. This is the same setting as Settings → Apps → Language, and the
     * system recreates the activity once it changes.
     */
    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private void showLanguageMenu(View anchor) {
        String[] tags = {"", "en", "zh-CN"};
        LocaleManager localeManager = getSystemService(LocaleManager.class);
        String current = localeManager.getApplicationLocales().toLanguageTags();

        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 0, 0, R.string.language_system);
        menu.getMenu().add(0, 1, 1, "English");
        menu.getMenu().add(0, 2, 2, "中文");
        menu.getMenu().setGroupCheckable(0, true, true);
        int checked = current.isEmpty() ? 0 : current.startsWith("zh") ? 2 : 1;
        menu.getMenu().getItem(checked).setChecked(true);
        menu.setOnMenuItemClickListener(item -> {
            localeManager.setApplicationLocales(LocaleList.forLanguageTags(tags[item.getItemId()]));
            return true;
        });
        menu.show();
    }

    private void showMessage(String message) {
        lastStatus = null;
        main.post(() -> ComposeUi.setMessage(uiState, message));
    }

    // ---- rendering ----

    private String imsTech(int tech) {
        switch (tech) {
            case 0: return getString(R.string.tech_lte);
            case 1: return getString(R.string.tech_wifi);
            case 2: return getString(R.string.tech_cross_sim);
            case 3: return getString(R.string.tech_nr);
            case 4: return getString(R.string.tech_3g);
            default: return getString(R.string.tech_none);
        }
    }

    private void render(JSONObject s) {
        lastStatusJson = s;
        if (s.has("error")) {
            showMessage(getString(R.string.error, s.optString("error")));
            return;
        }
        JSONArray subs = s.optJSONArray("subs");
        simCount = subs == null ? 0 : subs.length();
        if (selectedTab > simCount + 1) selectedTab = 0;
        ComposeUi.setStatus(uiState, s.toString());
        ComposeUi.setMessage(uiState, null);
        maybeAutoCarrierFill(s);
        if (autoApplyPending && !autoAppliedThisSession) {
            autoApplyPending = false;
            autoAppliedThisSession = true;
            prefs().edit().putInt("lastAutoApplyBoot", bootCount()).apply();
            applyLastSettings();
        }
    }

    /**
     * Home tab quick actions: one-tap fix, re-register, TikTok fix (data SIM), iwlan VPN
     * exclusion, and auto-apply of the last modified settings.
     */
    private View buildQuickCard(JSONObject s, JSONArray subs) {
        LinearLayout c = card(getString(R.string.quick_title));
        LinearLayout btnRow = new LinearLayout(this);
        Button enable = button(getString(R.string.enable_selected), true, this::enableSelected);
        Button factory = button(getString(R.string.factory_reset), false, this::confirmFactoryReset);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, dp(52), 1);
        half.topMargin = dp(8);
        half.rightMargin = dp(6);
        enable.setLayoutParams(half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, dp(52), 1);
        half2.leftMargin = dp(6);
        half2.topMargin = dp(8);
        factory.setLayoutParams(half2);
        btnRow.addView(enable);
        btnRow.addView(factory);
        c.addView(btnRow);
        c.addView(divider());

        JSONObject dataSim = null;
        for (int i = 0; i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o != null && o.optBoolean("isDefaultData")) dataSim = o;
        }
        if (dataSim == null && subs.length() > 0) dataSim = subs.optJSONObject(0);
        // Home only picks the TikTok override country; on/off lives on the SIM page.
        if (dataSim != null) {
            int sub = dataSim.optInt("subId");
            c.addView(countryRow(sub));
        }
        c.addView(switchRow(getString(R.string.iwlan_excluded),
                getString(R.string.iwlan_excluded_hint),
                s.optBoolean("vpnByGoogleExcludesIwlan"),
                (svc, on) -> svc.setIwlanExcluded(on),
                on -> recordGlobal("iwlanExcluded", on)));
        c.addView(divider());
        c.addView(switchRowLocal(getString(R.string.auto_apply),
                getString(R.string.auto_apply_hint),
                prefs().getBoolean("autoApply", false), on -> {
                    prefs().edit().putBoolean("autoApply", on).apply();
                    if (on) {
                        if (lastStatusJson != null) snapshotCurrent(lastStatusJson);
                        autoAppliedThisSession = true;
                        applyLastSettings();
                    }
                }));
        c.addView(button(getString(R.string.auto_apply_now), false, () -> {
            if (!prefs().contains("lastSettings") && lastStatusJson != null) {
                snapshotCurrent(lastStatusJson);
            }
            applyLastSettings();
        }));
        c.addView(divider());
        c.addView(switchRowLocal(getString(R.string.auto_update),
                getString(R.string.auto_update_hint, BuildConfig.VERSION_NAME),
                prefs().getBoolean("autoUpdate", true),
                on -> prefs().edit().putBoolean("autoUpdate", on).apply()));
        c.addView(button(getString(R.string.check_update), false, () -> checkForUpdate(true)));
        return c;
    }

    // ---- last-settings snapshot / auto-apply ----


    // ---- TikTok country + in-app update ----

    private static final String[][] TIKTOK_COUNTRIES = {
            {"tw", "Taiwan 台湾"}, {"us", "United States 美国"}, {"jp", "Japan 日本"},
            {"kr", "South Korea 韩国"}, {"hk", "Hong Kong 香港"}, {"sg", "Singapore 新加坡"},
            {"gb", "United Kingdom 英国"}, {"de", "Germany 德国"}, {"fr", "France 法国"},
            {"au", "Australia 澳大利亚"}, {"ca", "Canada 加拿大"}, {"in", "India 印度"},
    };

    private String tiktokCountry() {
        return prefs().getString("tiktokCountry", "tw");
    }

    private String tiktokCountryName() {
        for (String[] c : TIKTOK_COUNTRIES) if (c[0].equals(tiktokCountry())) return c[1];
        return tiktokCountry();
    }

    private View countryRow(int sub) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(rounded(color(R.color.accent_bg), 20));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        row.setMinimumHeight(dp(56));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4);
        rowLp.bottomMargin = dp(4);
        row.setLayoutParams(rowLp);
        row.addView(iconBlock("music"));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(12), 0, 0, 0);
        labels.addView(text(getString(R.string.tiktok_country), 15, R.color.text, false));
        labels.addView(text(tiktokCountryName() + " (" + tiktokCountry() + ")",
                13, R.color.subtext, false));
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView chevron = text("›", 22, R.color.subtext, false);
        row.addView(chevron);
        pressAnim(row);
        row.setOnClickListener(v -> showCountrySheet(sub));
        return row;
    }

    /** Checks GitHub Releases; prompts with a download link when newer. */
    private void checkForUpdate(boolean manual) {
        statusExecutor.execute(() -> {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                        new java.net.URL("https://api.github.com/repos/xin0aini/"
                                + "Pixel-IMS-Next/releases/latest").openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(),
                                java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject rel = new JSONObject(sb.toString());
                String tag = rel.optString("tag_name", "").replaceFirst("^v", "");
                String apk = rel.optString("html_url", "");
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a != null && a.optString("name").endsWith(".apk")) {
                        apk = a.optString("browser_download_url", apk);
                    }
                }
                boolean newer = compareVersion(tag, BuildConfig.VERSION_NAME) > 0;
                String notes = rel.optString("body", "");
                String url = apk;
                main.post(() -> {
                    if (isDestroyed()) return;
                    if (newer) {
                        new AlertDialog.Builder(this)
                                .setTitle(getString(R.string.update_available, tag))
                                .setMessage(notes.length() > 600
                                        ? notes.substring(0, 600) + "…" : notes)
                                .setPositiveButton(R.string.update_download, (d, w) ->
                                        startActivity(new Intent(Intent.ACTION_VIEW,
                                                Uri.parse(url))))
                                .setNegativeButton(R.string.update_later, null)
                                .show();
                    } else if (manual) {
                        new AlertDialog.Builder(this)
                                .setMessage(getString(R.string.update_latest,
                                        BuildConfig.VERSION_NAME))
                                .setPositiveButton(android.R.string.ok, null)
                                .show();
                    }
                });
            } catch (Exception e) {
                if (manual) main.post(() -> {
                    if (!isDestroyed()) new AlertDialog.Builder(this)
                            .setMessage(getString(R.string.update_failed))
                            .setPositiveButton(android.R.string.ok, null).show();
                });
            }
        });
    }

    private static int compareVersion(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parseInt(pa[i]) : 0;
            int vb = i < pb.length ? parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); }
        catch (Exception e) { return 0; }
    }


    private static final String[] TIKTOK_FLAGS = {
            "🇹🇼", "🇺🇸", "🇯🇵", "🇰🇷", "🇭🇰", "🇸🇬",
            "🇬🇧", "🇩🇪", "🇫🇷", "🇦🇺", "🇨🇦", "🇮🇳"};

    /** Bottom-sheet two-column tile grid for the TikTok override country. */
    private void showCountrySheet(int sub) {
        android.app.Dialog dialog = new android.app.Dialog(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(rounded(color(R.color.bg), 28));
        sheet.setPadding(dp(20), dp(12), dp(20), dp(24));
        TextView handle = text("—", 14, R.color.subtext, true);
        handle.setGravity(Gravity.CENTER);
        sheet.addView(handle);
        TextView title = text(getString(R.string.tiktok_country), 18, R.color.text, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(4), 0, dp(14));
        sheet.addView(title);
        for (int i = 0; i < TIKTOK_COUNTRIES.length; i += 2) {
            LinearLayout gridRow = new LinearLayout(this);
            for (int j = i; j < Math.min(i + 2, TIKTOK_COUNTRIES.length); j++) {
                final int idx = j;
                boolean selected = TIKTOK_COUNTRIES[j][0].equals(tiktokCountry());
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(rounded(color(selected
                        ? R.color.accent_bg : R.color.card), 20));
                tile.setPadding(dp(16), dp(14), dp(16), dp(14));
                tile.addView(text(TIKTOK_FLAGS[j] + " " + TIKTOK_COUNTRIES[j][1],
                        15, R.color.text, selected));
                LinearLayout bottom = new LinearLayout(this);
                bottom.setPadding(0, dp(18), 0, 0);
                bottom.addView(text(TIKTOK_COUNTRIES[j][0], 13, R.color.subtext, false),
                        new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                if (selected) bottom.addView(text("✓", 16, R.color.accent, true));
                tile.addView(bottom);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                tlp.setMargins(dp(4), dp(4), dp(4), dp(4));
                tile.setLayoutParams(tlp);
                pressAnim(tile);
                tile.setOnClickListener(v -> {
                    String code = TIKTOK_COUNTRIES[idx][0];
                    prefs().edit().putString("tiktokCountry", code).apply();
                    dialog.dismiss();
                    java.util.List<Integer> enabled = new ArrayList<>();
                    if (lastStatusJson != null) {
                        JSONArray subs = lastStatusJson.optJSONArray("subs");
                        if (subs != null) for (int k = 0; k < subs.length(); k++) {
                            JSONObject o = subs.optJSONObject(k);
                            JSONObject feats = o == null ? null
                                    : o.optJSONObject("features");
                            if (feats != null && feats.optBoolean("tiktokFix")) {
                                enabled.add(o.optInt("subId"));
                            }
                        }
                    }
                    if (!enabled.isEmpty()) {
                        run(svc -> {
                            String last = "";
                            for (int id : enabled) {
                                last = svc.setImsFeature(id, "tiktokFix:" + code, true);
                            }
                            return last;
                        });
                    } else if (lastStatusJson != null) {
                        render(lastStatusJson);
                    }
                });
                gridRow.addView(tile);
            }
            sheet.addView(gridRow);
        }
        dialog.setContentView(sheet);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
        }
        sheetIn(dialog, sheet);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }

    private JSONObject loadLastSettings() {
        try {
            return new JSONObject(prefs().getString("lastSettings", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void saveLastSettings(JSONObject last) {
        prefs().edit().putString("lastSettings", last.toString()).apply();
    }

    private String slotOf(int subId) {
        JSONArray subs = lastStatusJson == null ? null : lastStatusJson.optJSONArray("subs");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o != null && o.optInt("subId") == subId) return o.optString("slot", "");
        }
        return "";
    }

    private JSONObject lastSimEntry(JSONObject last, int subId) throws Exception {
        JSONObject subs = last.optJSONObject("subs");
        if (subs == null) {
            subs = new JSONObject();
            last.put("subs", subs);
        }
        JSONObject entry = subs.optJSONObject(String.valueOf(subId));
        if (entry == null) {
            entry = new JSONObject();
            subs.put(String.valueOf(subId), entry);
        }
        String slot = slotOf(subId);
        if (!slot.isEmpty()) entry.put("slot", slot);
        return entry;
    }

    /** Records one user change so auto-apply can replay the last modified settings. */
    private void recordSimField(int subId, String field, boolean on) {
        try {
            JSONObject last = loadLastSettings();
            lastSimEntry(last, subId).put(field, on);
            saveLastSettings(last);
        } catch (Exception ignored) {
        }
    }

    private void recordFeature(int subId, String featureId, boolean on) {
        try {
            JSONObject last = loadLastSettings();
            JSONObject entry = lastSimEntry(last, subId);
            JSONObject feats = entry.optJSONObject("features");
            if (feats == null) {
                feats = new JSONObject();
                entry.put("features", feats);
            }
            feats.put(featureId, on);
            saveLastSettings(last);
        } catch (Exception ignored) {
        }
    }

    private void recordGlobal(String field, boolean on) {
        try {
            JSONObject last = loadLastSettings();
            JSONObject global = last.optJSONObject("global");
            if (global == null) {
                global = new JSONObject();
                last.put("global", global);
            }
            global.put(field, on);
            saveLastSettings(last);
        } catch (Exception ignored) {
        }
    }

    private void recordGlobal(String field, String value) {
        try {
            JSONObject last = loadLastSettings();
            JSONObject global = last.optJSONObject("global");
            if (global == null) {
                global = new JSONObject();
                last.put("global", global);
            }
            global.put(field, value);
            saveLastSettings(last);
        } catch (Exception ignored) {
        }
    }

    /** Snapshots the currently effective settings as the baseline for auto-apply. */
    private void snapshotCurrent(JSONObject s) {
        try {
            JSONObject last = new JSONObject();
            JSONObject global = new JSONObject();
            global.put("iwlanExcluded", s.optBoolean("vpnByGoogleExcludesIwlan"));
            global.put("captivePortalPreset",
                    s.optString("captivePortalPreset", "default"));
            last.put("global", global);
            JSONObject subs = new JSONObject();
            JSONArray arr = s.optJSONArray("subs");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                JSONObject entry = new JSONObject();
                entry.put("slot", o.optString("slot", ""));
                if (o.has("crossSim")) entry.put("crossSim", o.optBoolean("crossSim"));
                if (o.has("autoDataSwitch")) {
                    entry.put("autoDataSwitch", o.optBoolean("autoDataSwitch"));
                }
                if (o.has("networkBlocked")) {
                    entry.put("networkBlock", o.optBoolean("networkBlocked"));
                }
                if (o.has("wfcEnabled")) entry.put("wfcEnabled", o.optBoolean("wfcEnabled"));
                if (o.has("wfcRoamingEnabled")) {
                    entry.put("wfcRoamingEnabled", o.optBoolean("wfcRoamingEnabled"));
                }
                JSONObject feats = o.optJSONObject("features");
                if (feats != null) entry.put("features", new JSONObject(feats.toString()));
                subs.put(String.valueOf(o.optInt("subId")), entry);
            }
            last.put("subs", subs);
            saveLastSettings(last);
        } catch (Exception ignored) {
        }
    }

    private static void mergeEvents(JSONArray all, String raw) {
        try {
            JSONArray events = new JSONArray(raw);
            for (int i = 0; i < events.length(); i++) all.put(events.optJSONObject(i));
        } catch (Exception ignored) {
        }
    }

    /** Replays the last modified settings, skipping values that are already in effect. */
    private void applyLastSettings() {
        JSONObject last = loadLastSettings();
        if (last.length() == 0) {
            appendLog(getString(R.string.log_auto_apply_none));
            return;
        }
        runSettings(last, false, false);
    }

    /**
     * "Enable selected": write every currently selected setting as-is (force, so
     * switches that only read as on actually get written). No factory restore
     * first: that closed calling toggles and could fail to reopen them.
     */
    private void enableSelected() {
        JSONObject last = loadLastSettings();
        if (last.length() == 0 && lastStatusJson != null) {
            snapshotCurrent(lastStatusJson);
            last = loadLastSettings();
        }
        if (last.length() == 0) {
            appendLog(getString(R.string.log_auto_apply_none));
            return;
        }
        // Diff-only: options already in effect are detected from status and
        // skipped instead of being written again.
        runSettings(last, false, false);
    }

    private int bootCount() {
        try {
            return android.provider.Settings.Global.getInt(
                    getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, -1);
        } catch (Exception e) {
            return -1;
        }
    }

    private void confirmFactoryReset() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.factory_confirm_title)
                .setMessage(R.string.factory_confirm_message)
                .setPositiveButton(R.string.factory_reset, (d, w) -> {
                    prefs().edit().remove("lastSettings")
                            .putBoolean("autoApply", false).apply();
                    runSettings(null, true, true);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * Factory-restore events for every setting this app manages. IMS overrides are
     * reset first for every SIM; if that fails, abort before touching any calling
     * toggle so a broken override path cannot leave backup calling switched off.
     */
    private JSONArray factoryEvents(IPrivService svc, JSONObject status) throws Exception {
        JSONArray all = new JSONArray();
        JSONArray subs = status == null ? null : status.optJSONArray("subs");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o == null) continue;
            mergeEvents(all, svc.resetImsFeatures(o.optInt("subId")));
        }
        for (int i = 0; i < all.length(); i++) {
            JSONObject e = all.optJSONObject(i);
            if (e != null && e.has("error")) return all;
        }
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o == null) continue;
            int sub = o.optInt("subId");
            boolean isData = o.optBoolean("isDefaultData");
            mergeEvents(all, svc.setCrossSim(sub, false));
            if (!isData) {
                mergeEvents(all, svc.setNetworkBlock(sub, false));
                mergeEvents(all, svc.setAutoDataSwitch(sub, false));
                mergeEvents(all, svc.setWfc(sub, false));
                mergeEvents(all, svc.setWfcRoaming(sub, false));
            }
        }
        mergeEvents(all, svc.setCaptivePortalPreset("default"));
        mergeEvents(all, svc.setIwlanExcluded(false));
        return all;
    }

    private static boolean hasError(JSONArray events) {
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e != null && e.has("error")) return true;
        }
        return false;
    }

    /** Applies one SIM's saved settings in order; IMS features in one batch call. */
    private JSONArray applySimSettings(IPrivService svc, JSONObject entry,
            JSONObject cur, boolean force) throws Exception {
        JSONArray all = new JSONArray();
        int sub = cur.optInt("subId");
        JSONObject feats = entry.optJSONObject("features");
        JSONObject curFeats = cur.optJSONObject("features");
        if (feats != null) {
            JSONObject changes = new JSONObject();
            java.util.Iterator<String> fkeys = feats.keys();
            while (fkeys.hasNext()) {
                String id = fkeys.next();
                boolean on = feats.optBoolean(id);
                if (force || curFeats == null || !curFeats.has(id)
                        || curFeats.optBoolean(id) != on) {
                    changes.put(id, on);
                }
            }
            if (changes.length() > 0) {
                changes.put("_tiktokCountry", tiktokCountry());
                mergeEvents(all, svc.setImsFeatures(sub, changes.toString()));
            }
        }
        if (entry.has("crossSim") && (force
                || cur.optBoolean("crossSim") != entry.optBoolean("crossSim"))) {
            mergeEvents(all, svc.setCrossSim(sub, entry.optBoolean("crossSim")));
        }
        if (entry.has("autoDataSwitch") && cur.has("autoDataSwitch")
                && (force || cur.optBoolean("autoDataSwitch")
                        != entry.optBoolean("autoDataSwitch"))) {
            mergeEvents(all, svc.setAutoDataSwitch(sub,
                    entry.optBoolean("autoDataSwitch")));
        }
        if (entry.has("networkBlock") && cur.has("networkBlocked")
                && (force || cur.optBoolean("networkBlocked")
                        != entry.optBoolean("networkBlock"))) {
            mergeEvents(all, svc.setNetworkBlock(sub,
                    entry.optBoolean("networkBlock")));
        }
        if (entry.has("wfcEnabled") && cur.has("wfcEnabled")
                && (force || cur.optBoolean("wfcEnabled")
                        != entry.optBoolean("wfcEnabled"))) {
            mergeEvents(all, svc.setWfc(sub, entry.optBoolean("wfcEnabled")));
        }
        if (entry.has("wfcRoamingEnabled") && cur.has("wfcRoamingEnabled")
                && (force || cur.optBoolean("wfcRoamingEnabled")
                        != entry.optBoolean("wfcRoamingEnabled"))) {
            mergeEvents(all, svc.setWfcRoaming(sub,
                    entry.optBoolean("wfcRoamingEnabled")));
        }
        return all;
    }

    /**
     * Optionally factory-restores first, then replays a settings snapshot. With force,
     * every saved value is written even if it looks already in effect (needed right after
     * a factory restore, when the cached status no longer matches reality).
     */
    private void runSettings(JSONObject last, boolean factoryFirst, boolean force) {
        if (settingsRunning) return;
        IPrivService svc = service;
        if (svc == null) {
            connectShizuku();
            return;
        }
        settingsRunning = true;
        JSONObject status = lastStatusJson;
        appendLog(getString(R.string.running));
        executor.execute(() -> {
            JSONArray all = new JSONArray();
            String failure = null;
            try {
                boolean factoryFailed = false;
                if (factoryFirst) {
                    JSONArray factory = factoryEvents(svc, status);
                    for (int i = 0; i < factory.length(); i++) {
                        all.put(factory.optJSONObject(i));
                    }
                    factoryFailed = hasError(factory);
                }
                if (last != null && !factoryFailed) {
                    JSONArray curSubs = status == null ? null : status.optJSONArray("subs");
                    JSONObject savedSubs = last.optJSONObject("subs");
                    if (savedSubs != null) {
                        // SIMs are independent: apply them in parallel, merge the
                        // logs back in SIM order.
                        java.util.List<java.util.concurrent.Future<JSONArray>> futures =
                                new java.util.ArrayList<>();
                        ExecutorService pool = Executors.newFixedThreadPool(2);
                        java.util.Iterator<String> keys = savedSubs.keys();
                        while (keys.hasNext()) {
                            String savedId = keys.next();
                            JSONObject entry = savedSubs.optJSONObject(savedId);
                            if (entry == null) continue;
                            JSONObject cur = null;
                            for (int i = 0; curSubs != null && i < curSubs.length(); i++) {
                                JSONObject o = curSubs.optJSONObject(i);
                                if (o != null
                                        && String.valueOf(o.optInt("subId")).equals(savedId)) {
                                    cur = o;
                                }
                            }
                            if (cur == null) {
                                String slot = entry.optString("slot", "");
                                for (int i = 0; curSubs != null && i < curSubs.length(); i++) {
                                    JSONObject o = curSubs.optJSONObject(i);
                                    if (o != null && !slot.isEmpty()
                                            && slot.equals(o.optString("slot", ""))) {
                                        cur = o;
                                    }
                                }
                            }
                            if (cur == null) continue;
                            JSONObject entryF = entry;
                            JSONObject curF = cur;
                            futures.add(pool.submit(
                                    () -> applySimSettings(svc, entryF, curF, force)));
                        }
                        pool.shutdown();
                        for (java.util.concurrent.Future<JSONArray> f : futures) {
                            JSONArray part = f.get();
                            for (int i = 0; i < part.length(); i++) {
                                all.put(part.optJSONObject(i));
                            }
                        }
                    }
                    JSONObject global = last.optJSONObject("global");
                    if (global != null) {
                        String preset = global.optString("captivePortalPreset", null);
                        if (preset == null && global.has("captivePortalFix")) {
                            preset = global.optBoolean("captivePortalFix")
                                    ? "google_cn" : "default";
                        }
                        if (preset != null && (force || (status != null
                                && !preset.equals(status.optString(
                                        "captivePortalPreset", "default"))))) {
                            mergeEvents(all, svc.setCaptivePortalPreset(preset));
                        }
                        if (global.has("iwlanExcluded") && (force || (status != null
                                && status.optBoolean("vpnByGoogleExcludesIwlan")
                                        != global.optBoolean("iwlanExcluded")))) {
                            mergeEvents(all, svc.setIwlanExcluded(
                                    global.optBoolean("iwlanExcluded")));
                        }
                    }
                }
            } catch (Exception e) {
                failure = e.toString();
            }
            String log = failure != null ? getString(R.string.failed, failure)
                    : all.length() == 0 ? getString(R.string.log_auto_apply_done)
                    : formatEvents(all);
            main.post(() -> {
                settingsRunning = false;
                appendLog(log);
                lastStatus = null;
                refresh();
            });
        });
    }

    private View buildBanner(JSONObject target, String dataSimName, boolean vpnBlocksIwlan, JSONArray subs) {
        int tech = target == null ? -1 : target.optInt("imsTech", -1);
        boolean ok = target != null && bannerOk(target);

        LinearLayout c = card(null);
        if (target == null) {
            c.addView(text("✗  " + getString(R.string.banner_no_sim), 16, R.color.bad, true));
            return c;
        }
        String simName = target.optString("name");
        String title = getString(ok ? R.string.banner_ok : R.string.banner_bad, simName);
        LinearLayout hero = new LinearLayout(this);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        TextView circle = text(ok ? "✓" : "!", 26, R.color.card, true);
        circle.setGravity(Gravity.CENTER);
        GradientDrawable circleBg = new GradientDrawable();
        circleBg.setShape(GradientDrawable.OVAL);
        circleBg.setColor(color(ok ? R.color.ok : R.color.bad));
        circle.setBackground(circleBg);
        hero.addView(circle, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        heroText.setPadding(dp(14), 0, 0, 0);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text(title, 19, R.color.text, true));
        View smallSignal = signalGroup(subs, false);
        LinearLayout.LayoutParams sglp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sglp.leftMargin = dp(8);
        smallSignal.setLayoutParams(sglp);
        titleRow.addView(smallSignal);
        heroText.addView(titleRow);
        LinearLayout badges = new LinearLayout(this);
        badges.setPadding(0, dp(6), 0, 0);
        TextView b1 = badge(target.optBoolean("imsRegistered")
                ? getString(R.string.badge_ims_on) : getString(R.string.badge_ims_off),
                target.optBoolean("imsRegistered"));
        badges.addView(b1);
        if (target.optBoolean("imsRegistered") && (tech == 1 || tech == 2)) {
            TextView b2 = badge(tech == 2
                    ? getString(R.string.via_cross_sim, dataSimName)
                    : getString(R.string.via_wifi), true);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(6);
            b2.setLayoutParams(blp);
            badges.addView(b2);
        }
        heroText.addView(badges);
        hero.addView(heroText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        hero.addView(signalGroup(subs, true));
        c.addView(hero);
        if (breathing != null) breathing.cancel();
        if (ok && animEnabled()) {
            breathing = android.animation.ObjectAnimator.ofFloat(circle,
                    "scaleX", 1f, 1.08f);
            breathing.setDuration(900);
            breathing.setRepeatMode(android.animation.ValueAnimator.REVERSE);
            breathing.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            breathing.addUpdateListener(a -> circle.setScaleY(circle.getScaleX()));
            breathing.start();
        }
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o == null) continue;
            String eff = o.optString("effectiveFeatures", "");
            if (eff.isEmpty()) continue;
            StringBuilder names = new StringBuilder();
            for (String id : eff.split(" · ")) {
                if (names.length() > 0) names.append(" · ");
                names.append(featureShortLabel(id.trim()));
            }
            TextView line = text(o.optString("name") + ": " + names, 12, R.color.ok, true);
            line.setPadding(0, dp(6), 0, 0);
            c.addView(line);
        }

        // Registration alone does not prove calls will go through: a carrier can still
        // reject an outgoing call by location ("Wi-Fi calling is not supported in this
        // area"), so surface the Wi-Fi Calling / roaming problems even when IMS is up.
        List<String> problems = new ArrayList<>();
        if (!wfcWanted(target)) {
            for (String p : problems) {
                TextView t = text("·  " + p, 13, R.color.text, false);
                t.setPadding(0, dp(4), 0, 0);
                c.addView(t);
            }
            return c;
        }
        for (WfcDiagnosis.Problem p : WfcDiagnosis.diagnose(
                target.has("wfcEnabled"), target.optBoolean("wfcEnabled"),
                target.has("wfcRoamingEnabled"), target.optBoolean("wfcRoamingEnabled"),
                target.has("wfcAvailable"), target.optBoolean("wfcAvailable"),
                target.optString("homeMcc", null), target.optString("servingOperator", null),
                target.optBoolean("networkRoaming"))) {
            switch (p) {
                case CARRIER_WFC_UNAVAILABLE:
                    problems.add(getString(R.string.problem_carrier_wfc));
                    break;
                case WFC_OFF:
                    problems.add(getString(R.string.problem_wfc_off));
                    break;
                case WFC_ROAMING_OFF:
                    problems.add(getString(R.string.problem_wfc_roaming_off));
                    break;
                case CAMPED_ABROAD:
                    // Only a warning when everything else is on: the carrier may still
                    // geoblock by exit IP, which no local setting can override.
                    if (ok) problems.add(getString(R.string.problem_camped_abroad));
                    break;
            }
        }
        if (!ok) {
            if (!target.optBoolean("autoDataSwitch")) problems.add(getString(R.string.problem_auto_switch));
            if (!target.optBoolean("crossSim")) problems.add(getString(R.string.problem_cross_sim));
            if (target.has("crossSimAvailable") && !target.optBoolean("crossSimAvailable")) {
                problems.add(getString(R.string.problem_carrier));
            }
            if (vpnBlocksIwlan) problems.add(getString(R.string.problem_vpn));
            if (pdnLayer(target) != WfcDiagnosis.PdnLayer.OK_WIFI) {
                problems.add(getString(R.string.pdn_diagnosis) + ": "
                        + pdnDiagnosisText(target));
            }
            if (problems.isEmpty()) problems.add(getString(R.string.problem_none));
        }
        for (String p : problems) {
            TextView t = text("·  " + p, 13, R.color.text, false);
            t.setPadding(0, dp(4), 0, 0);
            c.addView(t);
        }
        return c;
    }

    private View buildSimCard(JSONObject o) {
        int sub = o.optInt("subId");
        boolean isData = o.optBoolean("isDefaultData");
        LinearLayout c = card(isData ? getString(R.string.sim_data, o.optString("name")) : o.optString("name"));
        TextView meta = text(getString(R.string.sim_meta, sub, o.optString("slot")), 12, R.color.subtext, false);
        meta.setPadding(0, 0, 0, dp(6));
        c.addView(meta);
        c.addView(sectionHeader(getString(R.string.section_calling)));
        if (!isData) {
            c.addView(switchRow(getString(R.string.auto_switch), getString(R.string.auto_switch_hint),
                    o.optBoolean("autoDataSwitch"), (svc, on) -> svc.setAutoDataSwitch(sub, on),
                    on -> recordSimField(sub, "autoDataSwitch", on)));
        }
        if (!isData) {
            c.addView(switchRow(getString(R.string.network_block),
                    getString(R.string.network_block_hint),
                    o.optBoolean("networkBlocked"),
                    (svc, on) -> svc.setNetworkBlock(sub, on),
                    on -> {
                        recordSimField(sub, "networkBlock", on);
                        if (on) appendLog(getString(R.string.log_network_block_slow));
                    }));
        }
        c.addView(switchRow(getString(R.string.cross_sim), null,
                o.optBoolean("crossSim"), (svc, on) -> svc.setCrossSim(sub, on),
                on -> recordSimField(sub, "crossSim", on)));
        if (!isData && o.has("wfcEnabled")) {
            c.addView(switchRow(getString(R.string.wfc), getString(R.string.wfc_hint),
                    o.optBoolean("wfcEnabled"), (svc, on) -> svc.setWfc(sub, on),
                    on -> recordSimField(sub, "wfcEnabled", on)));
            c.addView(switchRow(getString(R.string.wfc_roaming),
                    getString(R.string.wfc_roaming_hint),
                    o.optBoolean("wfcRoamingEnabled"),
                    (svc, on) -> svc.setWfcRoaming(sub, on),
                    on -> recordSimField(sub, "wfcRoamingEnabled", on)));
        }
        JSONObject feats = o.optJSONObject("features");
        if (feats != null) {
            c.addView(sectionHeader(getString(R.string.section_ims)));
            String eff = o.optString("effectiveFeatures", "");
            if (!eff.isEmpty()) {
                List<String> names = new ArrayList<>();
                for (String id : eff.split(" · ")) names.add(featureShortLabel(id.trim()));
                String label = getString(R.string.effective_label);
                SpannableString line = new SpannableString(
                        label + String.join(" · ", names));
                line.setSpan(new ForegroundColorSpan(color(R.color.ok)),
                        label.length(), line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                line.setSpan(new StyleSpan(Typeface.BOLD),
                        label.length(), line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                TextView e = text(line, 12, R.color.subtext, false);
                e.setPadding(0, dp(2), 0, dp(4));
                c.addView(e);
            }
            for (ImsFeatures.Feature f : ImsFeatures.ALL) {
                if (!feats.has(f.id)) continue;
                c.addView(switchRow(featureLabel(f.id), featureHint(f.id),
                        feats.optBoolean(f.id),
                        (svc, on) -> svc.setImsFeature(sub,
                                "tiktokFix".equals(f.id)
                                        ? "tiktokFix:" + tiktokCountry() : f.id, on),
                        on -> recordFeature(sub, f.id, on)));
            }
            c.addView(button(getString(R.string.reset_features), false,
                    () -> run(svc -> svc.resetImsFeatures(sub))));
        }
        c.addView(divider());
        if (o.has("crossSimAvailable")) {
            boolean avail = o.optBoolean("crossSimAvailable");
            c.addView(statusRow(getString(R.string.carrier_allows), getString(avail ? R.string.yes : R.string.no), avail));
        }
        if (o.has("wfcAvailable")) {
            boolean avail = o.optBoolean("wfcAvailable");
            c.addView(statusRow(getString(R.string.carrier_allows_wfc),
                    getString(avail ? R.string.yes : R.string.no), avail));
        }
        if (!isData && o.has("servingOperator")) {
            String serving = o.optString("servingOperator");
            boolean abroad = WfcDiagnosis.isCampedAbroad(o.optString("homeMcc", null),
                    serving, o.optBoolean("networkRoaming"));
            c.addView(statusRow(getString(R.string.serving_network),
                    serving.isEmpty() ? getString(R.string.none)
                            : serving + (abroad ? " · " + getString(R.string.roaming) : ""),
                    !abroad));
        }
        int tech = o.optInt("imsTech", -1);
        boolean reg = o.optBoolean("imsRegistered");
        c.addView(statusRow(getString(R.string.ims), reg ? imsTech(tech) : getString(R.string.tech_none), reg));
        // The data SIM registers IMS on its own cellular network, so its iwlan state is irrelevant.
        JSONObject iw = o.optJSONObject("iwlan");
        if (iw != null && !isData && wfcWanted(o)) {
            boolean net = iw.optBoolean("networkConnected");
            boolean epdg = iw.optBoolean("epdgConnected");
            c.addView(statusRow(getString(R.string.iwlan_network), getString(net ? R.string.available : R.string.unavailable), net));
            c.addView(statusRow(getString(R.string.epdg_tunnel), epdg ? getString(R.string.epdg_connected, iw.optString("ikeNetwork")) : getString(R.string.epdg_disconnected), epdg));
        }
        TextView diag = text(getString(R.string.pdn_diagnosis) + ": "
                + pdnDiagnosisText(o), 13,
                pdnDiagnosisNeutral(o) ? R.color.subtext
                        : pdnDiagnosisOk(o) ? R.color.ok : R.color.bad, false);
        diag.setPadding(0, dp(6), 0, 0);
        c.addView(diag);
        return c;
    }

    private View buildNetworkCard(JSONObject s) {
        LinearLayout c = card(getString(R.string.section_network));
        String preset = s.optString("captivePortalPreset", "default");
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(rounded(color(R.color.accent_bg), 20));
        row.setPadding(dp(16), dp(10), dp(12), dp(10));
        row.setMinimumHeight(dp(56));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(4);
        rowLp.bottomMargin = dp(4);
        row.setLayoutParams(rowLp);
        row.addView(iconBlock("globe"));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(12), 0, 0, 0);
        labels.addView(text(getString(R.string.captive_portal_fix), 15,
                R.color.text, false));
        labels.addView(text(getString(R.string.captive_portal_preset_current,
                CaptivePresets.NAMES[CaptivePresets.indexOf(preset)]),
                13, R.color.subtext, false));
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(text("›", 22, R.color.subtext, false));
        pressAnim(row);
        row.setOnClickListener(v -> showCaptiveSheet(preset));
        c.addView(row);
        c.addView(button(getString(R.string.captive_latency_test), false,
                this::testCaptiveLatency));
        return c;
    }

    /** Bottom-sheet preset picker, same tile style as the TikTok country sheet. */
    private void showCaptiveSheet(String current) {
        android.app.Dialog dialog = new android.app.Dialog(this);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(rounded(color(R.color.bg), 28));
        sheet.setPadding(dp(20), dp(12), dp(20), dp(24));
        TextView handle = text("—", 14, R.color.subtext, true);
        handle.setGravity(Gravity.CENTER);
        sheet.addView(handle);
        TextView title = text(getString(R.string.captive_portal_fix), 18,
                R.color.text, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(4), 0, dp(14));
        sheet.addView(title);
        for (int i = 0; i < CaptivePresets.IDS.length; i += 2) {
            LinearLayout gridRow = new LinearLayout(this);
            for (int j = i; j < Math.min(i + 2, CaptivePresets.IDS.length); j++) {
                final int idx = j;
                boolean selected = CaptivePresets.IDS[j].equals(current);
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(rounded(color(selected
                        ? R.color.accent_bg : R.color.card), 20));
                tile.setPadding(dp(16), dp(14), dp(16), dp(14));
                tile.addView(text(CaptivePresets.NAMES[j], 15, R.color.text, selected));
                LinearLayout bottom = new LinearLayout(this);
                bottom.setPadding(0, dp(18), 0, 0);
                bottom.addView(text(CaptivePresets.HOSTS[j] == null
                                ? getString(R.string.captive_preset_default_hint)
                                : CaptivePresets.HOSTS[j],
                        12, R.color.subtext, false),
                        new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                if (selected) bottom.addView(text("✓", 16, R.color.accent, true));
                tile.addView(bottom);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                tlp.setMargins(dp(4), dp(4), dp(4), dp(4));
                tile.setLayoutParams(tlp);
                pressAnim(tile);
                tile.setOnClickListener(v -> {
                    dialog.dismiss();
                    recordGlobal("captivePortalPreset", CaptivePresets.IDS[idx]);
                    run(svc -> svc.setCaptivePortalPreset(CaptivePresets.IDS[idx]));
                });
                gridRow.addView(tile);
            }
            sheet.addView(gridRow);
        }
        dialog.setContentView(sheet);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
        }
        sheetIn(dialog, sheet);
    }

    /** Times each preset's HTTPS generate_204 endpoint in parallel; shows results in UI and log. */
    public void testCaptiveLatency() {
        appendLog(getString(R.string.captive_latency_running));
        main.post(() -> ComposeUi.setLatencyRunning(uiState, true));
        java.util.concurrent.ExecutorService pool =
                Executors.newFixedThreadPool(CaptivePresets.HOSTS.length - 1);
        java.util.List<java.util.concurrent.Future<String[]>> futures = new ArrayList<>();
        for (int i = 1; i < CaptivePresets.HOSTS.length; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                long start = System.currentTimeMillis();
                String result;
                long sortMs = Long.MAX_VALUE;
                try {
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                            new java.net.URL("https://" + CaptivePresets.HOSTS[idx]
                                    + "/generate_204").openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(5000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "PixelIMSNext");
                    int code = conn.getResponseCode();
                    long ms = System.currentTimeMillis() - start;
                    sortMs = ms;
                    result = code == 204 ? ms + " ms" : ms + " ms (HTTP " + code + ")";
                    conn.disconnect();
                } catch (Exception e) {
                    result = getString(R.string.captive_latency_failed)
                            + " (" + e.getClass().getSimpleName() + ")";
                }
                return new String[]{CaptivePresets.NAMES[idx], result,
                        String.valueOf(sortMs)};
            }));
        }
        pool.shutdown();
        new Thread(() -> {
            java.util.List<String[]> results = new ArrayList<>();
            for (java.util.concurrent.Future<String[]> f : futures) {
                try { results.add(f.get(12, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (Exception e) {
                    results.add(new String[]{"?", getString(R.string.captive_latency_failed),
                            String.valueOf(Long.MAX_VALUE)});
                }
            }
            results.sort((a, b) -> Long.compare(
                    Long.parseLong(a[2]), Long.parseLong(b[2])));
            StringBuilder sb = new StringBuilder(getString(R.string.captive_latency_done));
            StringBuilder ui = new StringBuilder();
            for (String[] r : results) {
                sb.append("\n").append(r[0]).append(": ").append(r[1]);
                if (ui.length() > 0) ui.append("\n");
                ui.append(r[0]).append("\t").append(r[1]);
            }
            String log = sb.toString();
            String uiText = ui.toString();
            main.post(() -> {
                ComposeUi.setLatency(uiState, uiText);
                appendLog(log);
            });
        }).start();
    }

    private View buildVpnCard(JSONObject s, JSONArray vpns) {
        LinearLayout c = card(getString(R.string.vpn));
        if (vpns == null || vpns.length() == 0) {
            c.addView(statusRow(getString(R.string.current_vpn), getString(R.string.none), true));
        } else {
            for (int i = 0; i < vpns.length(); i++) {
                JSONObject v = vpns.optJSONObject(i);
                String owner = v.optString("owner", "?");
                c.addView(text(appLabel(owner), 14, R.color.text, true));
                boolean bypass = !v.optBoolean("coversUid1000");
                c.addView(statusRow(getString(R.string.iwlan_bypasses_vpn), getString(bypass ? R.string.yes : R.string.no), bypass));
            }
        }
        c.addView(divider());

        TextView sub = text(getString(R.string.vpn_by_google_list), 15, R.color.text, true);
        c.addView(sub);
        if (s.has("vpnExclusionError")) {
            return c;
        }

        TextView carrierHint = text(getString(R.string.carrier_list_hint), 12, R.color.subtext, false);
        carrierHint.setPadding(0, dp(8), 0, 0);
        c.addView(carrierHint);
        EditText csv = new EditText(this);
        csv.setText(carrierCsv);
        csv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        csv.setTextColor(color(R.color.text));
        csv.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        csv.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) carrierCsv = csv.getText().toString();
        });
        c.addView(csv);
        c.addView(button(getString(R.string.carrier_list_button), false, () -> {
            carrierCsv = csv.getText().toString();
            run(svc -> svc.injectCarrierList(carrierCsv));
        }));

        JSONArray list = s.optJSONArray("exclusionList");
        int n = list == null ? 0 : list.length();
        TextView count = text(getResources().getQuantityString(R.plurals.excluded_count, n, n), 13, R.color.subtext, false);
        count.setPadding(0, dp(14), 0, dp(4));
        c.addView(count);
        List<String> pkgs = new ArrayList<>();
        for (int i = 0; i < n; i++) pkgs.add(list.optString(i));
        // iwlan first so it is easy to spot.
        if (pkgs.remove(IWLAN)) pkgs.add(0, IWLAN);
        for (String pkg : pkgs) c.addView(appRow(pkg));
        return c;
    }

    private String appLabel(String pkg) {
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            return ai.loadLabel(getPackageManager()).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    private View appRow(String pkg) {
        boolean iwlan = IWLAN.equals(pkg);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        if (iwlan) row.setBackground(rounded(color(R.color.accent_bg), 10));

        ImageView icon = new ImageView(this);
        Drawable d = null;
        try {
            d = getPackageManager().getApplicationIcon(pkg);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        if (d != null) icon.setImageDrawable(d);
        row.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(28)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(12), 0, 0, 0);
        labels.addView(text(iwlan ? getString(R.string.iwlan_label) : appLabel(pkg), 14,
                iwlan ? R.color.accent : R.color.text, iwlan));
        labels.addView(text(pkg, 11, R.color.subtext, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    // ---- Compose UI bridge: existing logic, new rendering ----
    public String themeId() { return theme(); }
    public String themeLabelPublic() { return themeLabel(); }
    public boolean nightMode() { return isNight(); }
    public boolean animOn() { return animEnabled(); }
    public int paletteColor(int slot) {
        int[] ids = {R.color.bg, R.color.card, R.color.accent, R.color.accent_bg,
                R.color.ok_track, R.color.switch_track_off};
        return color(ids[slot]);
    }
    public String[] themeIds() {
        String[] out = new String[THEMES.length];
        for (int i = 0; i < THEMES.length; i++) out[i] = THEMES[i][0];
        return out;
    }
    public String[] themeNames() {
        boolean zh = getResources().getConfiguration().getLocales().get(0)
                .getLanguage().startsWith("zh");
        String[] out = new String[THEMES.length];
        for (int i = 0; i < THEMES.length; i++) out[i] = zh ? THEMES[i][1] : THEMES[i][2];
        return out;
    }
    public int[] themeSwatches(int idx) {
        if (idx == 0) return new int[]{0xFFF2B8C6, 0xFFA8C8EC, 0xFFB8E0C8};
        int[] pal = PALETTES[idx][0];
        return new int[]{0xFF000000 | pal[3], 0xFF000000 | pal[4], 0xFF000000 | pal[2]};
    }
    public void selectTheme(String id) {
        prefs().edit().putString("theme", id).apply();
        ComposeUi.setThemeId(uiState, id);
    }
    public void onShizukuBadge() { shizukuAction(); }
    public void refreshNow() { lastStatus = null; refresh(); }
    public void setLanguageTag(String tag) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            LocaleManager lm = getSystemService(LocaleManager.class);
            if (lm != null) lm.setApplicationLocales(LocaleList.forLanguageTags(tag));
        }
    }
    public String languageTag() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            LocaleManager lm = getSystemService(LocaleManager.class);
            if (lm != null) return lm.getApplicationLocales().toLanguageTags();
        }
        return "";
    }
    public boolean prefBool(String key, boolean def) { return prefs().getBoolean(key, def); }
    public String tiktokCountryCode() { return tiktokCountry(); }
    public String tiktokCountryLabel() { return tiktokCountryName(); }
    public String[][] tiktokCountries() { return TIKTOK_COUNTRIES; }
    public String[] tiktokFlags() { return TIKTOK_FLAGS; }
    public void selectCountry(String code) {
        prefs().edit().putString("tiktokCountry", code).apply();
        java.util.List<Integer> enabled = new ArrayList<>();
        if (lastStatusJson != null) {
            JSONArray subs = lastStatusJson.optJSONArray("subs");
            if (subs != null) for (int k = 0; k < subs.length(); k++) {
                JSONObject o = subs.optJSONObject(k);
                JSONObject feats = o == null ? null : o.optJSONObject("features");
                if (feats != null && feats.optBoolean("tiktokFix")) {
                    enabled.add(o.optInt("subId"));
                }
            }
        }
        if (!enabled.isEmpty()) {
            run(svc -> {
                JSONArray all = new JSONArray();
                for (int id : enabled) {
                    mergeEvents(all, svc.setImsFeature(id, "tiktokFix:" + code, true));
                }
                return all.toString();
            });
        } else {
            lastStatus = null;
            refresh();
        }
    }
    public void toggleIwlan(boolean on) {
        recordGlobal("iwlanExcluded", on);
        run("home:iwlan", on, svc -> svc.setIwlanExcluded(on));
    }
    public void toggleAutoApply(boolean on) {
        prefs().edit().putBoolean("autoApply", on).apply();
        if (on) {
            if (lastStatusJson != null) snapshotCurrent(lastStatusJson);
            autoAppliedThisSession = true;
            applyLastSettings();
        }
    }
    public void toggleAutoUpdate(boolean on) {
        prefs().edit().putBoolean("autoUpdate", on).apply();
    }
    public void applyLastNow() {
        if (!prefs().contains("lastSettings") && lastStatusJson != null) {
            snapshotCurrent(lastStatusJson);
        }
        applyLastSettings();
    }
    public void checkUpdateNow() { checkForUpdate(true); }
    public void enableSelectedNow() { clearAllPending(); enableSelected(); }
    public void factoryResetNow() {
        clearAllPending();
        prefs().edit().remove("lastSettings").putBoolean("autoApply", false).apply();
        runSettings(null, true, true);
    }
    public void selectCaptive(String id) {
        recordGlobal("captivePortalPreset", id);
        run(svc -> svc.setCaptivePortalPreset(id));
    }
    public void toggleSimField(int sub, String field, boolean on) {
        recordSimField(sub, field, on);
        switch (field) {
            case "autoDataSwitch": run("sim:" + sub + ":autoDataSwitch", on,
                    svc -> svc.setAutoDataSwitch(sub, on)); break;
            case "networkBlock":
                if (on) appendLog(getString(R.string.log_network_block_slow));
                run("sim:" + sub + ":networkBlock", on,
                    svc -> svc.setNetworkBlock(sub, on)); break;
            case "crossSim": run("sim:" + sub + ":crossSim", on,
                    svc -> svc.setCrossSim(sub, on)); break;
            case "wfcEnabled": run("sim:" + sub + ":wfcEnabled", on,
                    svc -> svc.setWfc(sub, on)); break;
            case "wfcRoamingEnabled": run("sim:" + sub + ":wfcRoamingEnabled", on,
                    svc -> svc.setWfcRoaming(sub, on)); break;
        }
    }
    public void toggleFeature(int sub, String id, boolean on) {
        recordFeature(sub, id, on);
        run("sim:" + sub + ":feat:" + id, on, svc -> svc.setImsFeature(sub,
                "tiktokFix".equals(id) ? "tiktokFix:" + tiktokCountry() : id, on));
    }
    public void resetFeatures(int sub) { clearAllPending(); run(svc -> svc.resetImsFeatures(sub)); }
    public void injectCarrier(String csv) {
        carrierCsv = csv;
        run(svc -> svc.injectCarrierList(csv));
    }
    public String carrierCsvValue() { return carrierCsv; }
    public void clearLog() {
        logBuffer.setLength(0);
        ComposeUi.setLog(uiState, "");
    }
    public String featureLabelPublic(String id) { return featureLabel(id); }
    public String featureHintPublic(String id) {
        String h = featureHint(id);
        return h == null ? "" : h;
    }
    public String featureShortPublic(String id) { return featureShortLabel(id); }
    public String imsTechPublic(int tech) { return imsTech(tech); }
    public String appLabelPublic(String pkg) { return appLabel(pkg); }
    public String[] featureIds() {
        String[] out = new String[ImsFeatures.ALL.size()];
        for (int i = 0; i < ImsFeatures.ALL.size(); i++) out[i] = ImsFeatures.ALL.get(i).id;
        return out;
    }
    // ---- carrier data completion (phase 2+3) ----

    private final java.util.Set<String> carrierFillInFlight =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private boolean carrierFillReapplied;

    /** Fill status for the profile card: stored state + current plan. */
    public String carrierFillStateJson(String subJson) {
        try {
            JSONObject sub = new JSONObject(subJson);
            JSONObject plan = CarrierFill.plan(this, sub);
            JSONObject state = CarrierFill.load(this, CarrierFill.simKey(sub));
            JSONObject out = new JSONObject();
            out.put("state", state.optString("state", CarrierFill.STATE_IDLE));
            out.put("missing", plan.optInt("missing"));
            out.put("overrides", plan.optInt("overrides"));
            out.put("confidence", plan.optString("confidence"));
            out.put("pendingRollback", state.optBoolean("pendingRollback"));
            JSONArray manual = new JSONArray();
            JSONArray planItems = plan.optJSONArray("items");
            for (int i = 0; planItems != null && i < planItems.length(); i++) {
                JSONObject it = planItems.optJSONObject(i);
                if (it == null || !"apn".equals(it.optString("kind"))) continue;
                JSONArray row = it.optJSONArray("row");
                JSONObject m = new JSONObject();
                m.put("name", "PixelIMSNext " + it.optString("type")
                        .toUpperCase(java.util.Locale.ROOT));
                m.put("apn", row == null ? "" : row.optString(1));
                m.put("type", it.optString("type"));
                m.put("mcc", it.optString("mcc"));
                m.put("mnc", it.optString("mnc"));
                manual.put(m);
            }
            out.put("manualApns", manual);
            return out.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public void undoCarrierFill(String subJson) {
        try {
            JSONObject sub = new JSONObject(subJson);
            int subId = sub.optInt("subId");
            String key = CarrierFill.simKey(sub);
            JSONObject state = CarrierFill.load(this, key);
            JSONArray items = state.optJSONArray("items");
            if (items == null || items.length() == 0) return;
            run(svc -> svc.rollbackCarrierFill(subId, items.toString(), false));
            state.put("state", CarrierFill.STATE_IDLE);
            state.put("items", new JSONArray());
            state.put("pendingRollback", false);
            CarrierFill.save(this, key, state);
            CarrierFill.log(this, "carrier completion undone by user "
                    + sub.optString("name"));
        } catch (Exception ignored) {
        }
    }

    /**
     * Automatic completion against the enabled switches. Runs once per
     * plan; observing/verified/rolled-back plans are not re-applied
     * (verified fills are re-applied once after reboot because overrides
     * are session-only). Low-confidence matches never override (plan
     * already enforces that); generic matches produce no items.
     */
    private void maybeAutoCarrierFill(JSONObject status) {
        JSONArray subs = status.optJSONArray("subs");
        if (subs == null || service == null) return;
        for (int i = 0; i < subs.length(); i++) {
            JSONObject sub = subs.optJSONObject(i);
            if (sub == null) continue;
            final int subId = sub.optInt("subId");
            final String key = CarrierFill.simKey(sub);
            executor.execute(() -> {
                try {
                    JSONObject plan = CarrierFill.plan(this, sub);
                    JSONArray items = plan.optJSONArray("items");
                    JSONObject state = CarrierFill.load(this, key);
                    String st = state.optString("state", CarrierFill.STATE_IDLE);

                    if (state.optBoolean("pendingRollback")) {
                        CarrierWatchService.startIfNeeded(this);
                        return;
                    }
                    // Re-apply verified/observing completion once per boot:
                    // CarrierConfig overrides do not survive reboot.
                    if ((CarrierFill.STATE_VERIFIED.equals(st)
                            || CarrierFill.STATE_OBSERVING.equals(st))
                            && state.optInt("appliedBoot", -2) != bootCount()
                            && bootCount() >= 0) {
                        JSONArray saved = state.optJSONArray("items");
                        if (saved != null && saved.length() > 0
                                && carrierFillInFlight.add(key)) {
                            try {
                                service.applyCarrierFill(subId, saved.toString());
                                state.put("appliedBoot", bootCount());
                                CarrierFill.save(this, key, state);
                                CarrierFill.log(this,
                                        "carrier completion re-applied after reboot "
                                                + sub.optString("name"));
                            } finally {
                                carrierFillInFlight.remove(key);
                            }
                        }
                        return;
                    }
                    if (items == null || items.length() == 0) return;
                    if (CarrierFill.STATE_FAILED.equals(st)
                            && plan.optString("hash").equals(state.optString("hash"))
                            && state.optInt("failedVersion", -1) == appVersionCode()) {
                        return;
                    }
                    if (CarrierFill.STATE_OBSERVING.equals(st)
                            || CarrierFill.STATE_VERIFIED.equals(st)
                            || CarrierFill.STATE_ROLLEDBACK.equals(st)) {
                        // Same SIM already handled; a rolled-back override
                        // must not be retried automatically.
                        if (plan.optString("hash").equals(state.optString("hash"))) {
                            return;
                        }
                        if (!CarrierFill.STATE_ROLLEDBACK.equals(st)) return;
                        // New plan after rollback: fills only.
                        JSONArray fills = new JSONArray();
                        for (int j = 0; j < items.length(); j++) {
                            JSONObject it = items.optJSONObject(j);
                            if (it != null && "fill".equals(it.optString("action"))) {
                                fills.put(it);
                            }
                        }
                        items = fills;
                        if (items.length() == 0) return;
                    }
                    if (!carrierFillInFlight.add(key)) return;
                    try {
                        boolean hasOverride = false;
                        for (int j = 0; j < items.length(); j++) {
                            if ("override".equals(items.optJSONObject(j)
                                    .optString("action"))) hasOverride = true;
                        }
                        String raw = service.applyCarrierFill(subId, items.toString());
                        JSONArray evts = new JSONArray(raw);
                        appendLog(formatEvents(evts));
                        boolean failed = false;
                        for (int j = 0; j < evts.length(); j++) {
                            JSONObject e = evts.optJSONObject(j);
                            if (e != null && e.has("error")) failed = true;
                        }
                        JSONObject next = new JSONObject();
                        next.put("state", failed ? CarrierFill.STATE_FAILED
                                : hasOverride ? CarrierFill.STATE_OBSERVING
                                : CarrierFill.STATE_VERIFIED);
                        next.put("failedVersion", appVersionCode());
                        next.put("hash", plan.optString("hash"));
                        next.put("items", items);
                        next.put("subId", subId);
                        next.put("simName", sub.optString("name"));
                        next.put("appliedAt", System.currentTimeMillis());
                        next.put("appliedBoot", bootCount());
                        next.put("bootCount", bootCount());
                        next.put("samples", 0);
                        next.put("regSamples", 0);
                        next.put("drops", 0);
                        next.put("shortCalls", 0);
                        CarrierFill.save(this, key, next);
                        CarrierFill.log(this, "carrier completion applied ("
                                + items.length() + " items, override=" + hasOverride
                                + ") " + sub.optString("name"));
                        if (hasOverride && !failed) {
                            main.post(() -> {
                                requestWatchPermissions();
                                CarrierWatchService.startIfNeeded(this);
                            });
                        }
                        main.post(() -> { lastStatus = null; refresh(); });
                    } finally {
                        carrierFillInFlight.remove(key);
                    }
                } catch (Exception e) {
                    CarrierFill.log(this, "carrier completion failed: " + e);
                }
            });
        }
    }

    private int appVersionCode() {
        try {
            return (int) getPackageManager()
                    .getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return -1;
        }
    }

    /** Manual APN fallback: copy parameters for system APN settings. */
    public void copyManualApn(String text) {
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("APN", text));
        }
        appendLog(getString(R.string.carrier_fill_apn_copied));
        refresh();
    }

    public void openApnSettings() {
        try {
            startActivity(new android.content.Intent(
                    android.provider.Settings.ACTION_APN_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new android.content.Intent(
                        android.provider.Settings.ACTION_WIRELESS_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    /** Notification + call-state permissions for observation; degrade if denied. */
    private void requestWatchPermissions() {
        java.util.List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.READ_PHONE_STATE);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 7103);
        }
    }

    /** IMS PDN failure layer for one SIM entry from the status dump. */
    private WfcDiagnosis.PdnLayer pdnLayer(JSONObject o) {
        JSONObject iw = o.optJSONObject("iwlan");
        String serving = o.optString("servingOperator", "");
        return WfcDiagnosis.classifyPdn(
                o.optBoolean("imsRegistered"), o.optInt("imsTech", -1),
                iw != null, iw != null && iw.optBoolean("networkConnected"),
                iw != null && iw.optBoolean("epdgConnected"),
                serving != null && !serving.isEmpty());
    }

    /**
     * Whether this SIM is meant to use Wi-Fi Calling at all. Some SIMs (e.g. a
     * roaming card happily on cellular VoLTE) never use it, so a missing ePDG
     * tunnel is not a failure for them and must not raise the red banner or
     * the PDN diagnosis. Desired state wins: the last-settings snapshot's
     * per-SIM wfcEnabled, then its vowifi feature selection. With no desired
     * state recorded, fall back to the SIM's current Wi-Fi Calling setting,
     * then to carrier config allowing WFC plus vowifi being effective.
     */
    public boolean wfcWanted(JSONObject o) {
        JSONObject entry = desiredSimEntry(o);
        if (entry != null) {
            if (entry.has("wfcEnabled")) return entry.optBoolean("wfcEnabled");
            JSONObject feats = entry.optJSONObject("features");
            if (feats != null && feats.has("vowifi")) return feats.optBoolean("vowifi");
        }
        if (o.has("wfcEnabled")) return o.optBoolean("wfcEnabled");
        if (!o.optBoolean("wfcAvailable")) return false;
        JSONObject feats = o.optJSONObject("features");
        if (feats != null && feats.has("vowifi")) return feats.optBoolean("vowifi");
        for (String id : o.optString("effectiveFeatures", "").split(" · ")) {
            if ("vowifi".equals(id.trim())) return true;
        }
        return false;
    }

    /** Snapshot entry for this SIM, by subId, then by slot (subIds change on swap). */
    private JSONObject desiredSimEntry(JSONObject o) {
        JSONObject subs = loadLastSettings().optJSONObject("subs");
        if (subs == null) return null;
        JSONObject entry = subs.optJSONObject(String.valueOf(o.optInt("subId")));
        if (entry != null) return entry;
        String slot = o.optString("slot", "");
        if (slot.isEmpty()) return null;
        java.util.Iterator<String> keys = subs.keys();
        while (keys.hasNext()) {
            JSONObject e = subs.optJSONObject(keys.next());
            if (e != null && slot.equals(e.optString("slot", ""))) return e;
        }
        return null;
    }

    /** Home banner is green when WFC is registered, or not wanted on this SIM. */
    public boolean bannerOk(JSONObject o) {
        if (!wfcWanted(o)) return true;
        int tech = o.optInt("imsTech", -1);
        return o.optBoolean("imsRegistered") && (tech == 1 || tech == 2);
    }

    /** Diagnosis row is informational, not a failure, when WFC is not wanted. */
    public boolean pdnDiagnosisNeutral(JSONObject o) {
        return !wfcWanted(o);
    }

    public String pdnDiagnosisText(JSONObject o) {
        if (!wfcWanted(o)) return getString(R.string.pdn_wfc_not_enabled);
        switch (pdnLayer(o)) {
            case OK_WIFI: return getString(R.string.pdn_ok_wifi);
            case OK_CELLULAR: return getString(R.string.pdn_ok_cellular);
            case CELLULAR_OK_WIFI_REJECTED:
                return getString(R.string.pdn_cellular_wifi_rejected);
            case DATA_NO_NETWORK: return getString(R.string.pdn_data_no_network);
            case IWLAN_IKE_REJECTED: return getString(R.string.pdn_iwlan_ike_rejected);
            case SIP_IMS_REJECTED: return getString(R.string.pdn_sip_rejected);
            case CELLULAR_IMS_REJECTED:
                return getString(R.string.pdn_cellular_rejected);
            default: return getString(R.string.pdn_unknown);
        }
    }

    public boolean pdnDiagnosisOk(JSONObject o) {
        return !wfcWanted(o) || WfcDiagnosis.pdnOk(pdnLayer(o));
    }

    /** Logs each SIM's diagnosis once per change, so a screenshot of the log
     *  tab shows which layer failed and when it moved. */
    private void logPdnDiagnosisChanges(JSONObject status) {
        JSONArray subs = status.optJSONArray("subs");
        for (int i = 0; subs != null && i < subs.length(); i++) {
            JSONObject o = subs.optJSONObject(i);
            if (o == null || !wfcWanted(o)) continue;
            String layer = pdnLayer(o).name();
            if (!layer.equals(lastPdnDiag.put(o.optInt("subId"), layer))) {
                appendLog(getString(R.string.log_pdn_diagnosis,
                        o.optString("name"), pdnDiagnosisText(o)));
            }
        }
    }

    public String[] problemsFor(String statusJson) {
        try {
            JSONObject s = new JSONObject(statusJson);
            JSONArray subs = s.optJSONArray("subs");
            JSONObject target = null;
            boolean vpnBlocks = false;
            JSONArray vpns = s.optJSONArray("vpns");
            for (int i = 0; vpns != null && i < vpns.length(); i++) {
                if (vpns.optJSONObject(i).optBoolean("coversUid1000")) vpnBlocks = true;
            }
            // Warn about the first non-data SIM that actually wants Wi-Fi
            // Calling; SIMs that do not use it never raise WFC problems.
            for (int i = 0; subs != null && i < subs.length(); i++) {
                JSONObject o = subs.optJSONObject(i);
                if (o == null || o.optBoolean("isDefaultData")) continue;
                if (target == null) target = o;
                if (wfcWanted(o)) { target = o; break; }
            }
            if (target == null || !wfcWanted(target)) return new String[0];
            int tech = target.optInt("imsTech", -1);
            boolean ok = target.optBoolean("imsRegistered") && (tech == 1 || tech == 2);
            List<String> problems = new ArrayList<>();
            for (WfcDiagnosis.Problem pr : WfcDiagnosis.diagnose(
                    target.has("wfcEnabled"), target.optBoolean("wfcEnabled"),
                    target.has("wfcRoamingEnabled"), target.optBoolean("wfcRoamingEnabled"),
                    target.has("wfcAvailable"), target.optBoolean("wfcAvailable"),
                    target.optString("homeMcc", null),
                    target.optString("servingOperator", null),
                    target.optBoolean("networkRoaming"))) {
                switch (pr) {
                    case CARRIER_WFC_UNAVAILABLE: problems.add(getString(R.string.problem_carrier_wfc)); break;
                    case WFC_OFF: problems.add(getString(R.string.problem_wfc_off)); break;
                    case WFC_ROAMING_OFF: problems.add(getString(R.string.problem_wfc_roaming_off)); break;
                    case CAMPED_ABROAD: if (ok) problems.add(getString(R.string.problem_camped_abroad)); break;
                }
            }
            if (!ok) {
                if (!target.optBoolean("autoDataSwitch")) problems.add(getString(R.string.problem_auto_switch));
                if (!target.optBoolean("crossSim")) problems.add(getString(R.string.problem_cross_sim));
                if (target.has("crossSimAvailable") && !target.optBoolean("crossSimAvailable")) problems.add(getString(R.string.problem_carrier));
                if (vpnBlocks) problems.add(getString(R.string.problem_vpn));
                if (pdnLayer(target) != WfcDiagnosis.PdnLayer.OK_WIFI) {
                    problems.add(getString(R.string.pdn_diagnosis) + ": "
                            + pdnDiagnosisText(target));
                }
                if (problems.isEmpty()) problems.add(getString(R.string.problem_none));
            }
            return problems.toArray(new String[0]);
        } catch (Exception e) {
            return new String[0];
        }
    }
}

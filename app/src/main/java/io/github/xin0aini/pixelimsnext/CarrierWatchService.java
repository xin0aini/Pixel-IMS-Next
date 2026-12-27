package io.github.xin0aini.pixelimsnext;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.telephony.ims.ImsMmTelManager;
import android.telephony.ims.RegistrationManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * Keep-alive + observation for carrier-data completion overrides.
 *
 * While an override is being observed (max 24 h), this foreground service
 * (specialUse type, low-importance notification) samples IMS registration
 * every 5 minutes and watches the user's own calls: a connected call
 * confirms the override, a failed/short call with deregistration (or two
 * consecutive short calls) rolls back to missing-only completion at once.
 * Registration drops are counted from ImsMmTelManager callbacks.
 *
 * Keep-alive combination (Android 17/18 compliant, no root):
 *  - this FGS while observing (survives app swipe-away; system may still
 *    kill it under pressure),
 *  - a persisted periodic JobScheduler job (CarrierWatchJobService,
 *    15 min) that re-checks expiry / pending rollback even if the FGS died,
 *  - a BOOT_COMPLETED receiver that reschedules the job, judges expiry
 *    after reboot, and restarts observation if still running.
 * Rollback itself runs through the Shizuku user service; if Shizuku is
 * unavailable the state is marked pendingRollback and retried by the job
 * and on next app open. Sampling is a few binder reads per 5 minutes;
 * battery impact is negligible next to the radio itself.
 */
public class CarrierWatchService extends Service {

    static final String CHANNEL = "carrier_watch";
    static final int NOTIF_ID = 7101;
    static final long SAMPLE_MS = 5L * 60 * 1000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<Integer, Boolean> registeredBySub = new HashMap<>();
    private final Map<Integer, Object> regCallbacks = new HashMap<>();
    private TelephonyCallback callCallback;
    private long callOffhookAt;
    private boolean deregDuringCall;

    public static void startIfNeeded(Context ctx) {
        if (!CarrierFill.anyObserving(ctx)) return;
        try {
            Intent i = new Intent(ctx, CarrierWatchService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            // Background FGS start can be refused; the periodic job and the
            // next app open still judge expiry/rollback.
            CarrierFill.log(ctx, "watch service start refused: " + t);
        }
        CarrierWatchJobService.schedule(ctx);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    getString(R.string.watch_channel),
                    NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(getString(R.string.watch_title))
                .setContentText(getString(R.string.watch_text))
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            CarrierFill.log(this, "startForeground failed: " + t);
        }
        registerCallbacks();
        main.removeCallbacks(sampleLoop);
        main.post(sampleLoop);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(sampleLoop);
        executor.shutdownNow();
        super.onDestroy();
    }

    private final Runnable sampleLoop = new Runnable() {
        @Override
        public void run() {
            executor.execute(() -> sampleAndJudge());
            main.postDelayed(this, SAMPLE_MS);
        }
    };

    /** Silent sampling + expiry judgement for every observing SIM. */
    private void sampleAndJudge() {
        JSONObject all = CarrierFill.loadAll(this);
        Iterator<String> keys = all.keys();
        boolean anyLeft = false;
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject state = all.optJSONObject(key);
            if (state == null) continue;
            if (state.optBoolean("pendingRollback")) {
                anyLeft = true;
                doRollback(key, state, "pending");
                continue;
            }
            if (!CarrierFill.isObserving(state)) continue;
            anyLeft = true;
            int subId = state.optInt("subId", -1);
            Boolean reg = registeredBySub.get(subId);
            try {
                state.put("samples", state.optInt("samples") + 1);
                if (reg != null && reg) {
                    state.put("regSamples", state.optInt("regSamples") + 1);
                }
            } catch (Exception ignored) {
            }
            CarrierFill.save(this, key, state);
            if (CarrierFill.unstable(state)) {
                doRollback(key, state, "unstable");
            } else {
                String verdict = CarrierFill.expiryVerdict(this, state);
                if ("rollback".equals(verdict)) doRollback(key, state, "expiry-unstable");
                else if ("verified".equals(verdict)) confirm(key, state, "expiry-stable");
            }
        }
        if (!anyLeft) main.post(this::stopSelf);
    }

    private void registerCallbacks() {
        JSONObject all = CarrierFill.loadAll(this);
        Iterator<String> keys = all.keys();
        while (keys.hasNext()) {
            JSONObject state = all.optJSONObject(keys.next());
            if (state == null || !CarrierFill.isObserving(state)) continue;
            int subId = state.optInt("subId", -1);
            if (subId < 0 || regCallbacks.containsKey(subId)) continue;
            try {
                ImsMmTelManager mm = getSystemService(
                        android.telephony.ims.ImsManager.class)
                        .getImsMmTelManager(subId);
                RegistrationManager.RegistrationCallback cb =
                        new RegistrationManager.RegistrationCallback() {
                            @Override
                            public void onRegistered(int imsRadioTech) {
                                registeredBySub.put(subId, true);
                            }

                            @Override
                            public void onUnregistered(
                                    android.telephony.ims.ImsReasonInfo info) {
                                Boolean was = registeredBySub.put(subId, false);
                                if (callOffhookAt > 0) deregDuringCall = true;
                                if (was != null && was) onDrop(subId);
                            }
                        };
                mm.registerImsRegistrationCallback(executor, cb);
                regCallbacks.put(subId, cb);
            } catch (Throwable t) {
                CarrierFill.log(this, "registration callback failed sub "
                        + subId + ": " + t);
            }
        }
        if (callCallback == null
                && checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                        == PackageManager.PERMISSION_GRANTED) {
            try {
                callCallback = new CallCallback();
                getSystemService(TelephonyManager.class)
                        .registerTelephonyCallback(executor, callCallback);
            } catch (Throwable t) {
                CarrierFill.log(this, "call callback failed: " + t);
            }
        }
    }

    private class CallCallback extends TelephonyCallback
            implements TelephonyCallback.CallStateListener {
        @Override
        public void onCallStateChanged(int state) {
            onCallState(state);
        }
    }

    private void onDrop(int subId) {
        JSONObject all = CarrierFill.loadAll(this);
        Iterator<String> keys = all.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject state = all.optJSONObject(key);
            if (state == null || !CarrierFill.isObserving(state)
                    || state.optInt("subId", -1) != subId) continue;
            try {
                state.put("drops", state.optInt("drops") + 1);
            } catch (Exception ignored) {
            }
            CarrierFill.save(this, key, state);
            CarrierFill.log(this, "IMS deregistered during observation ("
                    + state.optString("simName") + "), drops="
                    + state.optInt("drops"));
            if (CarrierFill.unstable(state)) doRollback(key, state, "drops");
        }
    }

    /**
     * The user's own call test ends observation: connected >= 5 s confirms;
     * a short call with deregistration, or two consecutive short calls,
     * is treated as cannot-call and rolls back immediately. A single
     * short call without deregistration is ambiguous (user hung up) and
     * only counted.
     */
    private void onCallState(int state) {
        if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
            callOffhookAt = System.currentTimeMillis();
            deregDuringCall = false;
        } else if (state == TelephonyManager.CALL_STATE_IDLE
                && callOffhookAt > 0) {
            long dur = System.currentTimeMillis() - callOffhookAt;
            boolean dereg = deregDuringCall;
            callOffhookAt = 0;
            executor.execute(() -> judgeCall(dur, dereg));
        }
    }

    private void judgeCall(long durationMs, boolean dereg) {
        JSONObject all = CarrierFill.loadAll(this);
        Iterator<String> keys = all.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject state = all.optJSONObject(key);
            if (state == null || !CarrierFill.isObserving(state)) continue;
            if (durationMs >= 5000) {
                confirm(key, state, "call-ok " + durationMs + "ms");
            } else {
                int shorts = state.optInt("shortCalls") + 1;
                try {
                    state.put("shortCalls", shorts);
                } catch (Exception ignored) {
                }
                CarrierFill.save(this, key, state);
                CarrierFill.log(this, "short call " + durationMs + "ms dereg="
                        + dereg + " (" + state.optString("simName") + ")");
                if (dereg || shorts >= 2) doRollback(key, state, "call-failed");
            }
        }
    }

    private void confirm(String key, JSONObject state, String why) {
        try {
            state.put("state", CarrierFill.STATE_VERIFIED);
            state.put("verdict", why);
            state.put("pendingRollback", false);
        } catch (Exception ignored) {
        }
        CarrierFill.save(this, key, state);
        CarrierFill.log(this, "carrier override verified (" + why + ") "
                + state.optString("simName"));
        if (!CarrierFill.anyObserving(this)) main.post(this::stopSelf);
    }

    /** Roll back overrides only; missing-data fills stay. */
    void doRollback(String key, JSONObject state, String why) {
        JSONArray items = state.optJSONArray("items");
        int subId = state.optInt("subId", -1);
        if (items == null || subId < 0) return;
        bindPrivService(svc -> {
            boolean ok = false;
            String detail = "";
            try {
                String raw = svc.rollbackCarrierFill(subId, items.toString(), true);
                detail = raw;
                ok = !raw.contains("\"error\"");
            } catch (Exception e) {
                detail = String.valueOf(e);
            }
            try {
                state.put("state", ok ? CarrierFill.STATE_ROLLEDBACK
                        : CarrierFill.STATE_OBSERVING);
                state.put("pendingRollback", !ok);
                state.put("verdict", "rollback:" + why);
            } catch (Exception ignored) {
            }
            CarrierFill.save(this, key, state);
            CarrierFill.log(this, "carrier override rollback (" + why + ") ok="
                    + ok + " " + state.optString("simName") + " " + detail);
            if (!CarrierFill.anyObserving(this)) main.post(this::stopSelf);
        });
    }

    interface PrivCall {
        void run(IPrivService svc);
    }

    /** One-shot Shizuku user-service bind for background rollback. */
    void bindPrivService(PrivCall call) {
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(BuildConfig.APPLICATION_ID,
                        PrivService.class.getName()))
                .daemon(false)
                .processNameSuffix("priv")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE);
        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                executor.execute(() -> {
                    try {
                        call.run(IPrivService.Stub.asInterface(binder));
                    } finally {
                        try {
                            Shizuku.unbindUserService(args, this, false);
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        try {
            if (!Shizuku.pingBinder()
                    || Shizuku.checkSelfPermission()
                            != PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException("Shizuku unavailable");
            }
            Shizuku.bindUserService(args, conn);
        } catch (Throwable t) {
            CarrierFill.log(this, "rollback bind failed: " + t);
            // Mark pending so job / next app open retries.
            JSONObject all = CarrierFill.loadAll(this);
            Iterator<String> keys = all.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject state = all.optJSONObject(key);
                if (state != null && CarrierFill.isObserving(state)) {
                    try {
                        state.put("pendingRollback", true);
                    } catch (Exception ignored) {
                    }
                    CarrierFill.save(this, key, state);
                }
            }
        }
    }
}

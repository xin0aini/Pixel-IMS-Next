package io.github.xin0aini.pixelimsnext;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

import java.util.Iterator;

/**
 * After reboot: CarrierConfig overrides are session-only and gone, so an
 * observation that was running is judged by its silent samples (reboot
 * ends the window). Verified/observing fills are re-applied on next app
 * open via auto-apply; here we reschedule the job and restart watching
 * for anything still pending (e.g. a rollback that never ran).
 */
public class CarrierBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        JSONObject all = CarrierFill.loadAll(ctx);
        Iterator<String> keys = all.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject state = all.optJSONObject(key);
            if (state == null || !CarrierFill.isObserving(state)) continue;
            String verdict = CarrierFill.expiryVerdict(ctx, state);
            if ("verified".equals(verdict)) {
                try {
                    state.put("state", CarrierFill.STATE_VERIFIED);
                    state.put("verdict", "reboot-stable");
                } catch (Exception ignored) {
                }
                CarrierFill.save(ctx, key, state);
                CarrierFill.log(ctx, "carrier override verified (reboot) "
                        + state.optString("simName"));
            } else if ("rollback".equals(verdict)) {
                try {
                    state.put("pendingRollback", true);
                } catch (Exception ignored) {
                }
                CarrierFill.save(ctx, key, state);
                CarrierFill.log(ctx, "carrier override rollback pending (reboot) "
                        + state.optString("simName"));
            }
        }
        if (CarrierFill.anyObserving(ctx)) {
            CarrierWatchJobService.schedule(ctx);
            CarrierWatchService.startIfNeeded(ctx);
        }
    }
}

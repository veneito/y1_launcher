package com.themoon.y1;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

final class DeviceStatus {
    private DeviceStatus() {}

    static JSONObject build(Context context, File mediaRoot) throws JSONException {
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int state = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        JSONObject status = new JSONObject();
        status.put("apiVersion", 1);
        status.put("firmware", Build.DISPLAY);
        status.put("androidSdk", Build.VERSION.SDK_INT);
        status.put("launcherVersion", BuildConfig.VERSION_NAME);
        status.put("totalBytes", mediaRoot.getTotalSpace());
        status.put("availableBytes", mediaRoot.getUsableSpace());
        status.put("batteryPercent", level >= 0 && scale > 0 ? 100 * level / scale : JSONObject.NULL);
        status.put("pluggedIn", battery == null ? JSONObject.NULL
                : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
        status.put("charging", state == BatteryManager.BATTERY_STATUS_CHARGING
                || state == BatteryManager.BATTERY_STATUS_FULL);
        JSONObject now = NowPlaying.toJson();
        status.put("nowPlaying", now == null ? JSONObject.NULL : now);
        return status;
    }
}

package com.example.esp_wifi_demo.core;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime permissions Wi-Fi Aware needs on this Android version.
 *
 * API 29-32: ACCESS_FINE_LOCATION (requested with ACCESS_COARSE_LOCATION).
 * API 33+:   NEARBY_WIFI_DEVICES, plus ACCESS_FINE_LOCATION because the
 *            manifest does not declare NEARBY_WIFI_DEVICES as neverForLocation.
 */
public final class WifiAwarePermissions {
    private WifiAwarePermissions() { }

    public static String[] required() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        return perms.toArray(new String[0]);
    }

    /**
     * Required permissions not granted yet, ready to pass to a permission
     * request; empty when all are granted. ACCESS_COARSE_LOCATION is added
     * alongside a missing ACCESS_FINE_LOCATION, since Android 12+ ignores a
     * fine-location request made on its own.
     */
    public static String[] missing(Context context) {
        List<String> missing = new ArrayList<>();
        for (String perm : required()) {
            if (ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED) {
                missing.add(perm);
                if (Manifest.permission.ACCESS_FINE_LOCATION.equals(perm)) {
                    missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
                }
            }
        }
        return missing.toArray(new String[0]);
    }

    public static boolean hasAll(Context context) {
        return missing(context).length == 0;
    }
}

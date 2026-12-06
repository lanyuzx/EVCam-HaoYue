package com.kooo.evcam;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;

import java.util.Locale;

/**
 * GPS/速度水印数据源。
 *
 * 只在“GPS/速度水印”开关开启时启动；每秒更新一次，
 * 供 {@link TimeWatermark} 在时间角标第二行显示。
 * 没有定位权限/没有定位点时返回空串，水印自动退回单行。
 */
final class GpsWatermarkProvider {

    private static final String TAG = "GpsWatermarkProvider";

    private static volatile String line = "";
    private static LocationManager locationManager;
    private static LocationListener listener;
    private static boolean started;

    private GpsWatermarkProvider() {
    }

    static synchronized void start(Context context) {
        if (started || context == null) return;
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            AppLog.w(TAG, "no location permission, GPS watermark disabled");
            return;
        }
        try {
            locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;
            listener = new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    update(location);
                }

                @Override
                public void onStatusChanged(String provider, int status, Bundle extras) {
                }

                @Override
                public void onProviderEnabled(String provider) {
                }

                @Override
                public void onProviderDisabled(String provider) {
                }
            };
            boolean requested = false;
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        1000L, 0f, listener, Looper.getMainLooper());
                requested = true;
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        1000L, 0f, listener, Looper.getMainLooper());
                requested = true;
            }
            started = requested;
            AppLog.i(TAG, "GPS watermark provider started=" + requested);
        } catch (Throwable t) {
            AppLog.w(TAG, "start failed: " + t.getMessage());
        }
    }

    static synchronized void stop() {
        if (!started && locationManager == null) return;
        try {
            if (locationManager != null && listener != null) {
                locationManager.removeUpdates(listener);
            }
        } catch (Throwable ignored) {
        }
        locationManager = null;
        listener = null;
        started = false;
        line = "";
        AppLog.i(TAG, "GPS watermark provider stopped");
    }

    static String getLine() {
        return line;
    }

    private static void update(Location location) {
        if (location == null) return;
        try {
            StringBuilder sb = new StringBuilder();
            if (location.hasSpeed()) {
                sb.append(Math.round(location.getSpeed() * 3.6f)).append(" km/h ");
            }
            sb.append(String.format(Locale.US, "%.5f,%.5f",
                    location.getLatitude(), location.getLongitude()));
            line = sb.toString();
        } catch (Throwable ignored) {
        }
    }
}

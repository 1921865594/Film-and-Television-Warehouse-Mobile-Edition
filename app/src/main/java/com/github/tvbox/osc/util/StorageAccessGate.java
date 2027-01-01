package com.github.tvbox.osc.util;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.ContextCompat;

/**
 * MBox storage permission gate.
 *
 * Android 11+ MANAGE_EXTERNAL_STORAGE is a special AppOp, not a normal runtime
 * permission. Environment.isExternalStorageManager() is the platform's
 * authoritative effective-state query. Do not infer this permission from
 * checkSelfPermission() or from whether one Download subdirectory happens to
 * be writable: those are different capabilities and caused false state
 * transitions on some ROMs.
 */
public final class StorageAccessGate {
    public static final int REQUEST_LEGACY_STORAGE = 30981;
    private static final String TAG = "MBoxStorage";
    private static final String OP_MANAGE_EXTERNAL_STORAGE = "android:manage_external_storage";

    private StorageAccessGate() {
    }

    public static boolean hasAccess(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                // This query reads the effective MANAGE_EXTERNAL_STORAGE AppOp
                // for this process/package, including the system's default-mode
                // permission fallback. It is the same API Android documents.
                return Environment.isExternalStorageManager();
            } catch (Throwable error) {
                Log.e(TAG, "Environment.isExternalStorageManager() 查询失败", error);
                // Only use AppOps as an emergency fallback when the platform
                // helper itself throws; never override an explicit false result.
                return isManageExternalStorageAppOpAllowed(context);
            }
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            // Android 10 uses MediaStore for Download/MBox and has no all-files
            // special-access screen. This gate is only about that feature.
            return true;
        }
        return hasLegacyStoragePermission(context);
    }

    /** Download logging on Android 10+ uses MediaStore and needs no broad access. */
    public static boolean canWriteDownloadLog(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true;
        return hasLegacyStoragePermission(context);
    }

    private static boolean hasLegacyStoragePermission(Context context) {
        boolean read = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean write = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        return read && write;
    }

    private static boolean isManageExternalStorageAppOpAllowed(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode = appOps.checkOpNoThrow(OP_MANAGE_EXTERNAL_STORAGE,
                    Process.myUid(), context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable error) {
            Log.w(TAG, "AppOps 全文件权限诊断失败", error);
            return false;
        }
    }

    /**
     * Emit a diagnostic snapshot without changing permissions. The system owns
     * the permission state; MBox never attempts to grant or revoke it itself.
     */
    public static void logState(Context context, String reason) {
        if (context == null) return;
        String packageName = context.getPackageName();
        int uid = Process.myUid();
        int targetSdk = -1;
        try {
            targetSdk = context.getApplicationInfo().targetSdkVersion;
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean environment = false;
            String environmentError = "";
            try {
                environment = Environment.isExternalStorageManager();
            } catch (Throwable error) {
                environmentError = error.getClass().getSimpleName() + ":" + error.getMessage();
            }
            int appOpMode = Integer.MIN_VALUE;
            try {
                AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
                if (appOps != null) {
                    appOpMode = appOps.checkOpNoThrow(OP_MANAGE_EXTERNAL_STORAGE, uid, packageName);
                }
            } catch (Throwable ignored) {
            }
            int permissionCheck = ContextCompat.checkSelfPermission(context,
                    Manifest.permission.MANAGE_EXTERNAL_STORAGE);
            Log.i(TAG, "reason=" + reason + " package=" + packageName + " uid=" + uid
                    + " sdk=" + Build.VERSION.SDK_INT + " targetSdk=" + targetSdk
                    + " isExternalStorageManager=" + environment
                    + " appOpMode=" + appOpMode
                    + " checkSelfPermission(non-runtime diagnostic only)=" + permissionCheck
                    + (environmentError.isEmpty() ? "" : " queryError=" + environmentError));
        } else {
            Log.i(TAG, "reason=" + reason + " package=" + packageName + " uid=" + uid
                    + " sdk=" + Build.VERSION.SDK_INT + " targetSdk=" + targetSdk
                    + " READ=" + ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
                    + " WRITE=" + ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE));
        }
    }

    /** Open the app-specific All files access screen only when access is absent. */
    public static boolean request(Activity activity) {
        if (activity == null) return false;
        if (hasAccess(activity)) {
            logState(activity, "request skipped: already granted");
            return true;
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            logState(activity, "launch app-specific all-files settings");
            Intent appIntent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            appIntent.setData(Uri.parse("package:" + activity.getPackageName()));
            try {
                activity.startActivity(appIntent);
                return true;
            } catch (Throwable first) {
                Log.w(TAG, "无法打开应用专属全文件授权页，尝试系统列表页", first);
                try {
                    Intent generalIntent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    activity.startActivity(generalIntent);
                    return true;
                } catch (Throwable second) {
                    Log.e(TAG, "无法打开全文件访问授权页", second);
                    return false;
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activity.requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQUEST_LEGACY_STORAGE);
            return true;
        }
        return true;
    }

    public static void openAppDetails(Activity activity) {
        if (activity == null) return;
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
        } catch (Throwable error) {
            Log.e(TAG, "无法打开应用权限设置", error);
        }
    }
}

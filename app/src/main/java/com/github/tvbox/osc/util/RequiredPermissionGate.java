package com.github.tvbox.osc.util;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * MBox 启动和小窗入口共用的必要权限状态机。
 *
 * Android 标准权限：全文件访问、悬浮窗、PiP AppOp、相机运行时权限。
 * 后台弹出界面属于 ROM 私有能力：目前只在 MIUI 上通过 AppOp 10021 检查；
 * 未提供可验证接口的 ROM 不伪造 DENIED，避免 AOSP/电视系统形成永久授权循环。
 */
public final class RequiredPermissionGate {
    private static final String TAG = "MBoxPermissionGate";
    private static final String OP_PICTURE_IN_PICTURE = "android:picture_in_picture";
    private static final int MIUI_OP_BACKGROUND_POPUP = 10021;

    public enum Step {
        ALL_FILES,
        OVERLAY,
        PICTURE_IN_PICTURE,
        BACKGROUND_POPUP,
        CAMERA
    }

    private RequiredPermissionGate() {
    }

    public static Step firstMissing(Context context) {
        if (context == null) return null;
        Step[] order = new Step[]{
                Step.ALL_FILES,
                Step.OVERLAY,
                Step.PICTURE_IN_PICTURE,
                Step.BACKGROUND_POPUP,
                Step.CAMERA
        };
        for (Step step : order) {
            if (isApplicable(context, step) && !isGranted(context, step)) return step;
        }
        return null;
    }

    public static boolean isApplicable(Context context, Step step) {
        if (context == null || step == null) return false;
        switch (step) {
            case ALL_FILES:
                // Android 10 用 MediaStore；Android 9 及以下使用 legacy runtime grant。
                return true;
            case OVERLAY:
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
            case PICTURE_IN_PICTURE:
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        && context.getPackageManager().hasSystemFeature("android.software.picture_in_picture");
            case BACKGROUND_POPUP:
                return isMiui();
            case CAMERA:
                return true;
            default:
                return false;
        }
    }

    public static boolean isGranted(Context context, Step step) {
        if (context == null || step == null) return false;
        if (!isApplicable(context, step)) return true;
        switch (step) {
            case ALL_FILES:
                return StorageAccessGate.hasAccess(context);
            case OVERLAY:
                try {
                    return Settings.canDrawOverlays(context);
                } catch (Throwable error) {
                    Log.e(TAG, "读取悬浮窗授权失败", error);
                    return false;
                }
            case PICTURE_IN_PICTURE:
                return isPipAppOpAllowed(context);
            case BACKGROUND_POPUP:
                Integer miuiMode = readMiuiBackgroundPopupMode(context);
                // 无法读取厂商私有 AppOp 时按“不适用/不可验证”处理，不锁死标准 Android。
                return miuiMode == null || miuiMode == AppOpsManager.MODE_ALLOWED;
            case CAMERA:
                return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED;
            default:
                return false;
        }
    }

    public static boolean hasAll(Context context) {
        return firstMissing(context) == null;
    }

    public static boolean isPipAppOpAllowed(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        if (!context.getPackageManager().hasSystemFeature("android.software.picture_in_picture")) return false;
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode = appOps.checkOpNoThrow(OP_PICTURE_IN_PICTURE,
                    Process.myUid(), context.getPackageName());
            // MODE_DEFAULT / MODE_FOREGROUND 是系统依权限默认策略或前台策略，不等同于显式拒绝。
            return mode == AppOpsManager.MODE_ALLOWED
                    || mode == AppOpsManager.MODE_DEFAULT
                    || mode == AppOpsManager.MODE_FOREGROUND;
        } catch (Throwable error) {
            Log.e(TAG, "读取 PiP AppOp 失败", error);
            return false;
        }
    }

    /**
     * 打开所需设置页。调用方应先持久化 pending step，并在 onResume 时复查。
     * CAMERA 和 Android 9 的传统存储权限由调用 Activity 通过 requestPermissions 请求。
     */
    public static boolean openSettings(Activity activity, Step step) {
        if (activity == null || step == null) return false;
        if (isGranted(activity, step)) return true;
        try {
            switch (step) {
                case ALL_FILES:
                    return StorageAccessGate.request(activity);
                case OVERLAY: {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(intent);
                    return true;
                }
                case PICTURE_IN_PICTURE: {
                    // 使用包名 URI 命中 AOSP 的 AppPictureInPictureSettingsActivity，直接打开 MBox 专属开关。
                    // 不先调用 resolveActivity：Android 11+ 包可见性可能让查询返回 null，但显式 action 仍可启动。
                    Intent pipSettings = new Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS");
                    pipSettings.setData(Uri.parse("package:" + activity.getPackageName()));
                    try {
                        activity.startActivity(pipSettings);
                        return true;
                    } catch (Throwable appSpecificFailure) {
                        Log.w(TAG, "无法打开应用专属 PiP 设置，回退 PiP 设置总页", appSpecificFailure);
                        Intent allPipSettings = new Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS");
                        try {
                            activity.startActivity(allPipSettings);
                            return true;
                        } catch (Throwable globalFailure) {
                            Log.w(TAG, "无法打开 PiP 设置页，回退应用详情", globalFailure);
                            return openAppDetails(activity);
                        }
                    }
                }
                case BACKGROUND_POPUP: {
                    if (!isMiui()) return true;
                    Intent miui = new Intent("miui.intent.action.APP_PERM_EDITOR");
                    miui.addCategory(Intent.CATEGORY_DEFAULT);
                    miui.putExtra("extra_pkgname", activity.getPackageName());
                    try {
                        // MIUI 权限编辑器在不同版本中的可见性/注册方式不同，不依赖 resolveActivity 预查询。
                        activity.startActivity(miui);
                        return true;
                    } catch (Throwable miuiFailure) {
                        Log.w(TAG, "无法打开 MIUI 权限编辑器，回退应用详情", miuiFailure);
                        return openAppDetails(activity);
                    }
                }
                case CAMERA:
                    return false;
                default:
                    return false;
            }
        } catch (Throwable error) {
            Log.e(TAG, "打开权限设置失败: " + step, error);
            if (step == Step.PICTURE_IN_PICTURE || step == Step.BACKGROUND_POPUP) {
                return openAppDetails(activity);
            }
            return false;
        }
    }

    public static boolean openAppDetails(Activity activity) {
        if (activity == null) return false;
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(intent);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "打开应用详情页失败", error);
            return false;
        }
    }

    public static String title(Step step) {
        if (step == null) return "必要权限";
        switch (step) {
            case ALL_FILES: return "需要所有文件访问权限";
            case OVERLAY: return "需要悬浮窗权限";
            case PICTURE_IN_PICTURE: return "需要画中画权限";
            case BACKGROUND_POPUP: return "需要后台弹出界面权限";
            case CAMERA: return "需要相机权限";
            default: return "需要必要权限";
        }
    }

    public static String description(Step step) {
        if (step == null) return "请授予 MBox 所需权限后继续使用。";
        switch (step) {
            case ALL_FILES:
                return "请在系统页面打开 MBox 的“允许访问所有文件”。Android 10 使用兼容存储接口，不需要此特殊开关。";
            case OVERLAY:
                return "请开启“显示在其他应用上层”，用于 MBox 的悬浮小窗功能。";
            case PICTURE_IN_PICTURE:
                return "请在应用信息的画中画设置中允许 MBox 创建画中画窗口。";
            case BACKGROUND_POPUP:
                return "请在 MIUI 权限管理中允许 MBox“后台弹出界面”。不同厂商系统的此项能力不相同。";
            case CAMERA:
                return "请允许 MBox 使用相机。建议选择“使用应用期间允许”，不要选择“仅这一次”。";
            default:
                return "请授予 MBox 所需权限后继续使用。";
        }
    }

    public static String diagnostic(Context context) {
        if (context == null) return "context=null";
        StringBuilder out = new StringBuilder();
        out.append("pkg=").append(context.getPackageName())
                .append(" uid=").append(Process.myUid())
                .append(" sdk=").append(Build.VERSION.SDK_INT)
                .append(" manufacturer=").append(Build.MANUFACTURER)
                .append(" allFiles=").append(StorageAccessGate.hasAccess(context))
                .append(" overlay=").append(Build.VERSION.SDK_INT < 23 || safeCanDrawOverlays(context))
                .append(" pipAppOp=").append(isPipAppOpAllowed(context))
                .append(" backgroundPopupApplicable=").append(isMiui())
                .append(" backgroundPopup=").append(isMiui() ? readMiuiBackgroundPopupMode(context) : "N/A")
                .append(" camera=").append(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA));
        return out.toString();
    }

    private static boolean safeCanDrawOverlays(Context context) {
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isMiui() {
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.ROOT);
        String brand = Build.BRAND == null ? "" : Build.BRAND.toLowerCase(Locale.ROOT);
        if (manufacturer.contains("xiaomi") || manufacturer.contains("redmi")
                || brand.contains("xiaomi") || brand.contains("redmi") || brand.equals("poco")) {
            return true;
        }
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Method get = props.getDeclaredMethod("get", String.class);
            Object value = get.invoke(null, "ro.miui.ui.version.name");
            return value != null && !String.valueOf(value).trim().isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** MIUI 私有 AppOp 10021 = 允许后台弹出界面；反射失败返回 null 表示不可验证。 */
    private static Integer readMiuiBackgroundPopupMode(Context context) {
        if (context == null || !isMiui()) return null;
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return null;
            Method check = appOps.getClass().getMethod("checkOpNoThrow",
                    int.class, int.class, String.class);
            Object result = check.invoke(appOps, MIUI_OP_BACKGROUND_POPUP,
                    Process.myUid(), context.getPackageName());
            return result instanceof Integer ? (Integer) result : null;
        } catch (Throwable error) {
            Log.w(TAG, "无法检查 MIUI 后台弹出界面 AppOp", error);
            return null;
        }
    }
}

package com.github.tvbox.osc.util;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * App-private startup and Java crash diagnostics.
 * Reports are written under files/crash-reports and do not require public storage permission.
 */
public final class CrashLog {
    private static final String TAG = "MBoxCrashLog";
    private static final Object LOCK = new Object();
    private static volatile Context appContext;
    private static volatile boolean installed;

    private CrashLog() { }

    /** Install as early as possible in Application.onCreate(). */
    public static synchronized void install(Context context) {
        if (context == null) return;
        Context applicationContext = context.getApplicationContext();
        appContext = applicationContext != null ? applicationContext : context;
        if (installed) return;

        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    StringBuilder report = new StringBuilder();
                    report.append("FATAL_UNCAUGHT\n")
                            .append("thread=").append(thread == null ? "unknown" : thread.getName()).append('\n')
                            .append("pid=").append(Process.myPid()).append('\n')
                            .append(deviceInfo()).append('\n')
                            .append(Log.getStackTraceString(throwable));
                    writeFile("last-crash.txt", report.toString(), false);
                    writeFile("startup.log", timestamp() + " FATAL_UNCAUGHT\n" + report + "\n", true);
                } catch (Throwable logError) {
                    Log.e(TAG, "写入私有崩溃日志失败", logError);
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                } else if (throwable != null) {
                    throwable.printStackTrace();
                }
            }
        });
        installed = true;
        recordStartup("CrashLog installed; " + deviceInfo());
    }

    /** Append lifecycle/startup progress. Safe to call before other app services initialize. */
    public static void recordStartup(String message) {
        writeFile("startup.log", timestamp() + " [STARTUP] " + String.valueOf(message) + "\n", true);
    }

    /** Persist a non-fatal initialization failure without terminating the process. */
    public static void recordFailure(String step, Throwable throwable) {
        String report = timestamp() + " [INIT_FAILURE] step=" + String.valueOf(step) + "\n"
                + (throwable == null ? "unknown error" : Log.getStackTraceString(throwable)) + "\n";
        writeFile("startup.log", report, true);
        writeFile("last-startup-error.txt", report, false);
        Log.e(TAG, "初始化步骤失败: " + step, throwable);
    }

    /** Run an optional initialization step without allowing it to kill the launcher process. */
    public static void runStartupStep(String step, Runnable action) {
        recordStartup("BEGIN " + step);
        try {
            action.run();
            recordStartup("OK " + step);
        } catch (Throwable throwable) {
            recordFailure(step, throwable);
        }
    }

    public static String getReportDirectory(Context context) {
        Context c = context == null ? appContext : context.getApplicationContext();
        if (c == null) return "unavailable";
        return new File(c.getFilesDir(), "crash-reports").getAbsolutePath();
    }

    private static String deviceInfo() {
        return "package=" + (appContext == null ? "unknown" : appContext.getPackageName())
                + " sdk=" + Build.VERSION.SDK_INT
                + " release=" + Build.VERSION.RELEASE
                + " device=" + Build.MANUFACTURER + "/" + Build.MODEL
                + " abi=" + (Build.SUPPORTED_ABIS == null ? "unknown" : java.util.Arrays.toString(Build.SUPPORTED_ABIS));
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static void writeFile(String name, String content, boolean append) {
        Context c = appContext;
        if (c == null) return;
        synchronized (LOCK) {
            File directory = new File(c.getFilesDir(), "crash-reports");
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory()) {
                Log.e(TAG, "无法创建私有日志目录: " + directory);
                return;
            }
            File file = new File(directory, name);
            try (FileOutputStream output = new FileOutputStream(file, append)) {
                output.write(String.valueOf(content).getBytes(StandardCharsets.UTF_8));
                output.flush();
            } catch (IOException error) {
                Log.e(TAG, "无法写入私有日志: " + file, error);
            }
        }
    }
}

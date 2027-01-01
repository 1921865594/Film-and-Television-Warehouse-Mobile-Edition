package com.github.tvbox.osc.util;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;

import com.orhanobut.hawk.Hawk;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MBox 单一公共日志写入器。
 * 日志文件只写入 Download/MBox，不在 getFilesDir()/cacheDir 创建第二份日志。
 * 默认关闭；开启后收集当前应用进程 Logcat、应用自定义日志、Activity 生命周期与 Java 崩溃堆栈。
 */
public final class MBoxLogManager {
    public static final String PREF_ENABLED = HawkConfig.RUNTIME_LOG_ENABLED;
    private static final String TAG = "MBoxRuntimeLog";
    private static final Object FILE_LOCK = new Object();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private static volatile Context appContext;
    private static volatile boolean initialized;
    private static volatile boolean logcatAvailable;
    private static volatile java.lang.Process logcatProcess;
    private static volatile Thread logcatThread;
    private static volatile String lastError = "";

    private static OutputStream outputStream;
    private static Uri mediaStoreUri;
    private static File outputFile;
    private static String outputName;

    private MBoxLogManager() { }

    /** 必须在 Hawk 初始化以后调用。 */
    public static synchronized void initialize(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        if (!initialized) {
            initialized = true;
            try {
                ((android.app.Application) appContext).registerActivityLifecycleCallbacks(
                        new android.app.Application.ActivityLifecycleCallbacks() {
                            @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle b) { record("LIFECYCLE", "created " + a.getClass().getName()); }
                            @Override public void onActivityStarted(android.app.Activity a) { record("LIFECYCLE", "started " + a.getClass().getName()); }
                            @Override public void onActivityResumed(android.app.Activity a) { record("LIFECYCLE", "resumed " + a.getClass().getName()); }
                            @Override public void onActivityPaused(android.app.Activity a) { record("LIFECYCLE", "paused " + a.getClass().getName()); }
                            @Override public void onActivityStopped(android.app.Activity a) { record("LIFECYCLE", "stopped " + a.getClass().getName()); }
                            @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) { record("LIFECYCLE", "saveInstanceState " + a.getClass().getName()); }
                            @Override public void onActivityDestroyed(android.app.Activity a) { record("LIFECYCLE", "destroyed " + a.getClass().getName()); }
                        });
            } catch (Throwable error) {
                Log.e(TAG, "注册 Activity 生命周期日志失败", error);
            }
        }
        if (isEnabled()) startIfPermitted();
    }

    public static boolean isEnabled() {
        if (!initialized) return false;
        try {
            return Hawk.get(PREF_ENABLED, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isRecording() {
        return RUNNING.get() && outputStream != null;
    }

    public static String getLastError() {
        return lastError;
    }

    /** 设置页开关调用。返回 true 表示公共目录日志文件已成功打开。 */
    public static synchronized boolean setEnabled(Context context, boolean enabled) {
        if (context != null) appContext = context.getApplicationContext();
        if (!enabled) {
            record("LOGGER", "运行日志已关闭");
            try { Hawk.put(PREF_ENABLED, false); } catch (Throwable error) { Log.e(TAG, "保存日志开关状态失败", error); }
            stop();
            lastError = "";
            return true;
        }
        try {
            Hawk.put(PREF_ENABLED, true);
        } catch (Throwable error) {
            lastError = "保存日志开关状态失败：" + error.getMessage();
            Log.e(TAG, lastError, error);
            return false;
        }
        startIfPermitted();
        if (!isRecording()) return false;
        record("LOGGER", "运行日志已开启；唯一输出目录：" + getTargetDescription());
        return true;
    }

    /** HomeActivity 从系统授权页返回后调用。 */
    public static synchronized void onStorageAccessAvailable(Context context) {
        if (context != null) appContext = context.getApplicationContext();
        if (isEnabled()) startIfPermitted();
    }

    private static synchronized void startIfPermitted() {
        if (!isEnabled() || appContext == null || RUNNING.get()) return;
        if (!StorageAccessGate.canWriteDownloadLog(appContext)) {
            lastError = "尚未获得公共 Download 目录写入权限";
            Log.w(TAG, lastError);
            return;
        }
        try {
            synchronized (FILE_LOCK) {
                openPublicLogOutput();
                RUNNING.set(true);
                writeLineLocked("============================================================");
                writeLineLocked("SESSION_START " + now());
                writeLineLocked("package=" + appContext.getPackageName()
                        + " sdk=" + Build.VERSION.SDK_INT
                        + " release=" + Build.VERSION.RELEASE
                        + " device=" + Build.MANUFACTURER + "/" + Build.MODEL
                        + " pid=" + Process.myPid());
                writeLineLocked("output=" + getTargetDescription() + "/" + outputName);
                writeLineLocked("logcat_scope=current_process pid=" + Process.myPid());
                publishMediaStoreEntryLocked();
            }
            lastError = "";
            startLogcatReader();
        } catch (Throwable error) {
            RUNNING.set(false);
            lastError = "无法在 Download/MBox 创建日志文件：" + error.getMessage();
            closeOutputQuietly();
            Log.e(TAG, lastError, error);
        }
    }

    /** 只建立公共 Download/MBox 目标；绝不回退到应用私有目录。 */
    private static void openPublicLogOutput() throws IOException {
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
        outputName = "MBox-" + stamp + "-pid" + Process.myPid() + ".log";
        outputStream = null;
        mediaStoreUri = null;
        outputFile = null;

        // Android 11+ 若全文件权限确实已授予，直接在用户指定的物理目录创建文件；
        // Android 10+ 的其余情况使用 MediaStore，确保不依赖 broad storage permission。
        boolean canUseDirectPath = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && StorageAccessGate.hasAccess(appContext));
        if (canUseDirectPath) {
            try {
                openFileSystemOutput();
            } catch (IOException directError) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw directError;
                Log.w(TAG, "直接写入 Download/MBox 失败，改用 MediaStore", directError);
                openMediaStoreOutput();
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openMediaStoreOutput();
        } else {
            openFileSystemOutput();
        }
        if (outputStream == null) throw new IOException("公共日志输出流初始化失败");
    }

    private static void openMediaStoreOutput() throws IOException {
        ContentResolver resolver = appContext.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, outputName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + File.separator + "MBox");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        mediaStoreUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (mediaStoreUri == null) throw new IOException("MediaStore 未能在 Download/MBox 创建日志项");
        outputStream = resolver.openOutputStream(mediaStoreUri, "w");
        if (outputStream == null) throw new IOException("MediaStore 返回空日志输出流");
        outputFile = null;
        // 先写入会话头，再取消 IS_PENDING，保证文件一出现就有真实内容。
    }

    private static void openFileSystemOutput() throws IOException {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File directory = new File(downloads, "MBox");
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建公共目录：" + directory.getAbsolutePath());
        }
        outputFile = new File(directory, outputName);
        outputStream = new FileOutputStream(outputFile, false);
        mediaStoreUri = null;
    }

    /** 日志头已落盘后立即发布 MediaStore 文件，使文件管理器可见。 */
    private static void publishMediaStoreEntryLocked() throws IOException {
        if (mediaStoreUri == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        ContentValues published = new ContentValues();
        published.put(MediaStore.MediaColumns.IS_PENDING, 0);
        int rows = appContext.getContentResolver().update(mediaStoreUri, published, null, null);
        if (rows <= 0) throw new IOException("MediaStore 发布 Download/MBox 日志文件失败");
    }

    private static void startLogcatReader() {
        Thread old = logcatThread;
        if (old != null && old.isAlive()) return;
        logcatThread = new Thread(new Runnable() {
            @Override public void run() {
                java.lang.Process process = null;
                BufferedReader reader = null;
                final int currentPid = Process.myPid();
                try {
                    // 优先让 logcat 在源头按 PID 过滤，降低旧设备上的输出量。
                    process = new ProcessBuilder("logcat", "-b", "main", "-b", "system", "-b", "crash",
                            "-v", "threadtime", "--pid=" + currentPid)
                            .redirectErrorStream(true).start();
                    logcatProcess = process;
                    reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                    logcatAvailable = true;
                    writeRawLine(now() + " [LOGGER] logcat 当前进程日志采集已启动 pid=" + currentPid);
                    String line;
                    boolean pidFilterUnsupported = false;
                    while (RUNNING.get() && (line = reader.readLine()) != null) {
                        String lower = line.toLowerCase(Locale.US);
                        if (line.startsWith("logcat:") || lower.contains("unknown option")
                                || lower.contains("unrecognized option") || lower.contains("invalid option")) {
                            writeRawLine(now() + " [LOGGER_ERROR] 当前系统不支持 logcat PID 参数：" + line);
                            pidFilterUnsupported = true;
                            logcatAvailable = false;
                            break;
                        }
                        writeRawLine(line);
                    }
                    closeQuietly(reader);
                    reader = null;
                    if (process != null) {
                        try { process.destroy(); } catch (Throwable ignored) { }
                        process = null;
                    }

                    // 兼容部分 Android 9/定制电视 ROM：不识别 --pid 时退回 threadtime，
                    // 在进程内按输出中的 PID 列二次过滤，避免把其他应用日志混进 MBox 文件。
                    if (RUNNING.get() && pidFilterUnsupported) {
                        process = new ProcessBuilder("logcat", "-b", "main", "-b", "system", "-b", "crash",
                                "-v", "threadtime")
                                .redirectErrorStream(true).start();
                        logcatProcess = process;
                        reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                        logcatAvailable = true;
                        writeRawLine(now() + " [LOGGER] 已启用旧系统 PID 二次过滤，pid=" + currentPid);
                        while (RUNNING.get() && (line = reader.readLine()) != null) {
                            String lower = line.toLowerCase(Locale.US);
                            if (line.startsWith("logcat:") || lower.contains("unknown option")
                                    || lower.contains("unrecognized option")) {
                                writeRawLine(now() + " [LOGGER_ERROR] logcat 兼容回退也失败：" + line);
                                logcatAvailable = false;
                                break;
                            }
                            if (isCurrentProcessThreadtimeLine(line, currentPid)) writeRawLine(line);
                        }
                    }
                    if (RUNNING.get() && !logcatAvailable) {
                        writeRawLine(now() + " [LOGGER_ERROR] logcat 采集不可用；应用显式日志和 Java 崩溃记录仍保留");
                    }
                } catch (Throwable error) {
                    logcatAvailable = false;
                    writeRawLine(now() + " [LOGGER_ERROR] 启动 logcat 失败：" + Log.getStackTraceString(error));
                    Log.e(TAG, "启动 logcat 失败", error);
                } finally {
                    closeQuietly(reader);
                    if (process != null) {
                        try { process.destroy(); } catch (Throwable ignored) { }
                    }
                    if (logcatProcess == process) logcatProcess = null;
                }
            }
        }, "MBox-logcat-reader");
        logcatThread.setDaemon(true);
        logcatThread.start();
    }

    private static boolean isCurrentProcessThreadtimeLine(String line, int pid) {
        if (TextUtils.isEmpty(line)) return false;
        try {
            String[] columns = line.trim().split("\\s+", 6);
            // threadtime: 日期 时间 PID TID 优先级 Tag: Message
            return columns.length >= 5 && Integer.parseInt(columns[2]) == pid;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 项目显式日志入口。开关关闭时不写文件。 */
    public static void record(String category, String message) {
        if (!isEnabled()) return;
        String safeCategory = TextUtils.isEmpty(category) ? "APP" : category;
        String safeMessage = message == null ? "null" : message;
        writeRawLine(now() + " [" + safeCategory + "] " + safeMessage);
    }

    public static void recordException(String category, String message, Throwable throwable) {
        if (!isEnabled()) return;
        StringBuilder text = new StringBuilder(message == null ? "异常" : message);
        if (throwable != null) text.append('\n').append(Log.getStackTraceString(throwable));
        record(category, text.toString());
    }

    /** 崩溃处理器调用：同步写入公共日志并 flush，然后交回系统默认处理器。 */
    public static void recordFatal(Thread thread, Throwable throwable) {
        if (!isEnabled()) return;
        if (!RUNNING.get()) startIfPermitted();
        StringBuilder text = new StringBuilder("FATAL_UNCAUGHT thread=")
                .append(thread == null ? "?" : thread.getName()).append('\n');
        if (throwable != null) text.append(Log.getStackTraceString(throwable));
        writeRawLine(now() + " [CRASH] " + text);
        synchronized (FILE_LOCK) {
            try { if (outputStream != null) outputStream.flush(); } catch (Throwable ignored) { }
        }
    }

    private static void writeRawLine(String line) {
        if (!isEnabled()) return;
        if (!RUNNING.get() || outputStream == null) startIfPermitted();
        synchronized (FILE_LOCK) {
            try {
                if (outputStream == null) return;
                writeLineLocked(line);
            } catch (Throwable error) {
                lastError = "日志写入失败：" + error.getMessage();
                Log.e(TAG, lastError, error);
            }
        }
    }

    private static void writeLineLocked(String line) throws IOException {
        if (outputStream == null) throw new IOException("日志输出流已经关闭");
        outputStream.write((String.valueOf(line) + "\n").getBytes(StandardCharsets.UTF_8));
        // 错误及生命周期日志需要在进程意外退出前尽可能落盘。
        outputStream.flush();
    }

    public static String getTargetDescription() {
        return "/storage/emulated/0/Download/MBox";
    }

    public static synchronized void stop() {
        RUNNING.set(false);
        java.lang.Process process = logcatProcess;
        logcatProcess = null;
        if (process != null) {
            try { process.destroy(); } catch (Throwable ignored) { }
        }
        Thread thread = logcatThread;
        logcatThread = null;
        if (thread != null) thread.interrupt();
        closeOutputQuietly();
        logcatAvailable = false;
    }

    private static void closeOutputQuietly() {
        synchronized (FILE_LOCK) {
            try { if (outputStream != null) outputStream.flush(); } catch (Throwable ignored) { }
            closeQuietly(outputStream);
            outputStream = null;
            outputFile = null;
            if (mediaStoreUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    // 若会话头写入/发布失败，删除孤立的 pending 媒体记录；正常文件不再 pending。
                    appContext.getContentResolver().delete(mediaStoreUri,
                            MediaStore.MediaColumns.IS_PENDING + "=1", null);
                } catch (Throwable ignored) { }
            }
            mediaStoreUri = null;
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try { closeable.close(); } catch (Throwable ignored) { }
    }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }
}

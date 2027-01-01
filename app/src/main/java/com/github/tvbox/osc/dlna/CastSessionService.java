package com.github.tvbox.osc.dlna;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.ui.activity.HomeActivity;
import com.github.tvbox.osc.util.LOG;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Call;
import okhttp3.Response;

/** Foreground cast-session owner: notification, edge bubble, remote controls and episode queue. */
public class CastSessionService extends Service {
    private static final String CHANNEL_ID = "mbox_cast_session";
    private static final int NOTIFICATION_ID = 3026;
    private static final String ACTION_START = "com.github.mbox.osc.cast.START";
    private static final String ACTION_NEXT = "com.github.mbox.osc.cast.NEXT";
    private static final String ACTION_PREVIOUS = "com.github.mbox.osc.cast.PREVIOUS";
    private static final String ACTION_TOGGLE = "com.github.mbox.osc.cast.TOGGLE";
    private static final String ACTION_STOP = "com.github.mbox.osc.cast.STOP";

    private static PendingSession pendingSession;

    private CastDevice device;
    private ArrayList<CastQueueItem> queue = new ArrayList<>();
    private int currentIndex;
    private int activeSourceIndex;
    private boolean autoPlay;
    private boolean paused;
    private boolean castActive;
    private boolean stopping;
    private boolean stopFinalized;
    private int playAttemptGeneration;
    private int monitorCallbackGeneration;
    private String activeResolvedUrl = "";
    /** Initial cast position, used once to distinguish a resumed current episode from stale renderer state. */
    private long monitorExpectedStartPositionMs;

    // Only the immediately following episode is prepared. We never skip to a later queue item
    // when every source for the next episode fails.
    private int preloadGeneration;
    private int preloadTargetIndex = -1;
    private boolean preloadInProgress;
    private boolean preloadFinished;
    private boolean preloadFailed;
    private boolean preloadNoNext;
    private boolean currentEpisodeEnded;
    /** Queue index whose natural-end event has already been consumed. */
    private int lastAutoAdvanceHandledIndex = -1;
    private final ArrayList<Integer> preloadSourceOrder = new ArrayList<>();
    private PreloadedEpisode preloadedNextEpisode;

    private WindowManager windowManager;
    private WindowManager.LayoutParams overlayParams;
    private View overlayView;
    /** 0=edge chip, 1=normal bubble, 2=expanded controls. */
    private int overlayState;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** Keeps the DLNA end-of-track monitor running while the Activity is backgrounded. */
    private PowerManager.WakeLock castWakeLock;
    /** Keeps the local Wi-Fi link available for UPnP control requests during long background sessions. */
    private WifiManager.WifiLock castWifiLock;
    private final Runnable shrinkOverlay = new Runnable() {
        @Override public void run() {
            if (overlayView != null && overlayState != 0) {
                overlayState = 0;
                renderOverlay();
            }
        }
    };

    public static void startSession(Context context, CastDevice device, List<CastQueueItem> queue,
                                    int currentIndex, int activeSourceIndex, boolean autoPlay,
                                    String initialResolvedUrl, long initialPositionMs) {
        if (context == null || device == null) return;
        PendingSession config = new PendingSession();
        config.device = device;
        config.queue = new ArrayList<>();
        if (queue != null) config.queue.addAll(queue);
        config.currentIndex = currentIndex;
        config.activeSourceIndex = Math.max(0, activeSourceIndex);
        config.autoPlay = autoPlay;
        config.initialResolvedUrl = initialResolvedUrl == null ? "" : initialResolvedUrl;
        config.initialPositionMs = Math.max(0L, initialPositionMs);
        pendingSession = config;
        Intent intent = new Intent(context, CastSessionService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Throwable error) {
            LOG.e("cast-session start failed: " + error.getMessage());
        }
    }

    /** Ask once after a successful cast. Denial does not block casting or the foreground service. */
    public static void requestBatteryOptimizationExemption(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        try {
            PowerManager power = (PowerManager) context.getSystemService(POWER_SERVICE);
            if (power == null || power.isIgnoringBatteryOptimizations(context.getPackageName())) return;
            SharedPreferences prefs = context.getSharedPreferences("cast_keep_alive", Context.MODE_PRIVATE);
            if (prefs.getBoolean("asked", false)) return;
            prefs.edit().putBoolean("asked", true).apply();
            Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + context.getPackageName()));
            if (!(context instanceof Activity)) request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(request);
        } catch (Throwable error) {
            try {
                Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                if (!(context instanceof Activity)) fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
            } catch (Throwable ignored) {
                LOG.i("cast-session battery optimization setting unavailable");
            }
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        createNotificationChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_START.equals(action)) {
            startInForeground();
            if (pendingSession != null) acceptPendingSession();
            else restorePersistedSession();
        } else if (ACTION_NEXT.equals(action)) {
            playIndex(currentIndex + 1, false);
        } else if (ACTION_PREVIOUS.equals(action)) {
            playIndex(currentIndex - 1, false);
        } else if (ACTION_TOGGLE.equals(action)) {
            togglePlayback();
        } else if (ACTION_STOP.equals(action)) {
            stopSession();
        }
        return START_STICKY;
    }

    private void acceptPendingSession() {
        PendingSession config = pendingSession;
        pendingSession = null;
        if (config == null) return;
        device = config.device;
        queue = config.queue;
        currentIndex = Math.max(0, Math.min(config.currentIndex, Math.max(0, queue.size() - 1)));
        activeSourceIndex = Math.max(0, config.activeSourceIndex);
        activeResolvedUrl = config.initialResolvedUrl == null ? "" : config.initialResolvedUrl;
        monitorExpectedStartPositionMs = config.initialPositionMs;
        autoPlay = config.autoPlay;
        paused = false;
        castActive = true;
        acquireCastKeepAliveLocks();
        savePersistedSession();
        // On a sticky service restart the Cling binding is gone; init() rebinds it.
        if (device.getType() == CastDevice.TYPE_DLNA) DLNACastManager.get().init(this);
        overlayState = 1;
        renderOverlay();
        updateNotification();
        if (device.getType() == CastDevice.TYPE_DLNA) {
            startPlaybackMonitorForCurrentItem();
        } else if (autoPlay) {
            preloadNextEpisode();
            LOG.i("cast-session: TVBox /action has no playback-end event; next episode is prepared but cannot be auto-triggered by the receiver");
        }
        LOG.i("cast-session started device=" + device.getName() + " type=" + device.getType()
                + " queue=" + queue.size() + " index=" + currentIndex + " autoPlay=" + autoPlay);
    }

    private void startInForeground() {
        Notification notification = buildNotification("正在建立投屏会话");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable error) {
            try { startForeground(NOTIFICATION_ID, notification); }
            catch (Throwable ignored) { LOG.e("cast-session foreground start failed: " + error.getMessage()); }
        }
        // Foreground service keeps process priority high, but does not itself hold a CPU/Wi-Fi
        // lock. Without these locks Doze or TV firmware may suspend the 2.5s DLNA monitor while
        // the overlay remains visible, so the natural-end event never reaches auto-next.
        acquireCastKeepAliveLocks();
    }

    private void acquireCastKeepAliveLocks() {
        boolean wakeHeld = false;
        boolean wifiHeld = false;
        try {
            PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
            if (powerManager != null) {
                if (castWakeLock == null) {
                    castWakeLock = powerManager.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":CastSession");
                    castWakeLock.setReferenceCounted(false);
                }
                if (!castWakeLock.isHeld()) castWakeLock.acquire();
                wakeHeld = castWakeLock.isHeld();
            }
        } catch (Throwable error) {
            LOG.e("cast-session CPU wake lock acquire failed: " + error.getMessage());
        }
        try {
            WifiManager wifiManager = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifiManager != null) {
                if (castWifiLock == null) {
                    castWifiLock = wifiManager.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            getPackageName() + ":CastSession");
                    castWifiLock.setReferenceCounted(false);
                }
                if (!castWifiLock.isHeld()) castWifiLock.acquire();
                wifiHeld = castWifiLock.isHeld();
            }
        } catch (Throwable error) {
            LOG.e("cast-session Wi-Fi lock acquire failed: " + error.getMessage());
        }
        boolean ignoringBatteryOptimization = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
                ignoringBatteryOptimization = powerManager != null
                        && powerManager.isIgnoringBatteryOptimizations(getPackageName());
            }
        } catch (Throwable ignored) { }
        LOG.i("cast-session keepalive active wakeLock=" + wakeHeld
                + " wifiLock=" + wifiHeld
                + " batteryOptimizationIgnored=" + ignoringBatteryOptimization
                + " castActive=" + castActive
                + " autoPlay=" + autoPlay);
    }

    private void releaseCastKeepAliveLocks() {
        try {
            if (castWifiLock != null && castWifiLock.isHeld()) castWifiLock.release();
        } catch (Throwable error) {
            LOG.i("cast-session Wi-Fi lock release failed: " + error.getMessage());
        } finally {
            castWifiLock = null;
        }
        try {
            if (castWakeLock != null && castWakeLock.isHeld()) castWakeLock.release();
        } catch (Throwable error) {
            LOG.i("cast-session CPU wake lock release failed: " + error.getMessage());
        } finally {
            castWakeLock = null;
        }
        LOG.i("cast-session keepalive locks released");
    }

    private String makeRendererMediaUrl(String resolvedUrl, HashMap<String, String> headers) {
        if (device != null && device.getType() == CastDevice.TYPE_DLNA) {
            return CastMediaProxy.registerTarget(this, resolvedUrl, headers, device);
        }
        return CastSourceResolver.makeRendererReachableUrl(this, resolvedUrl, device);
    }

    private void playIndex(int index, boolean automatic) {
        if (device == null || queue.isEmpty()) return;
        int direction = index >= currentIndex ? 1 : -1;
        if (!automatic) {
            while (index >= 0 && index < queue.size() && queue.get(index).getSources().isEmpty()) {
                index += direction;
            }
        }
        if (index < 0 || index >= queue.size()) {
            updateNotification(index >= queue.size() ? "已经播放到最后一集" : "已经是第一集");
            return;
        }
        DLNACastManager.get().stopPlaybackMonitor();
        monitorCallbackGeneration++;
        invalidatePreload();
        final int generation = ++playAttemptGeneration;
        currentIndex = index;
        activeSourceIndex = 0;
        activeResolvedUrl = "";
        monitorExpectedStartPositionMs = 0L;
        currentEpisodeEnded = false;
        lastAutoAdvanceHandledIndex = -1;
        paused = false;
        renderOverlay();
        savePersistedSession();
        CastQueueItem item = queue.get(index);
        List<CastSource> sources = item.getSources();
        if (sources.isEmpty()) {
            updateNotification("本集没有可用播放线路");
            return;
        }
        updateNotification(automatic ? "自动播放下一集：" + item.getTitle() : "正在切换：" + item.getTitle());
        trySource(item, sources, 0, automatic, generation);
    }

    private void trySource(final CastQueueItem item, final List<CastSource> sources,
                           final int sourceIndex, final boolean automatic, final int generation) {
        if (generation != playAttemptGeneration || device == null) return;
        if (sourceIndex >= sources.size()) {
            LOG.e("cast-session all source candidates failed: " + item.getTitle());
            if (automatic) {
                stopSessionWithMessage("下一集所有线路均无法投送，已结束投屏");
            } else {
                updateNotification("本集所有线路均不可用");
            }
            return;
        }
        final CastSource source = sources.get(sourceIndex);
        final String sourceLabel = TextUtils.isEmpty(source.getSourceName())
                ? "线路 " + (sourceIndex + 1) : source.getSourceName();
        updateNotification("解析" + sourceLabel + "：" + item.getTitle());
        CastSourceResolver.resolve(source, new CastSourceResolver.Callback() {
            @Override public void onResolved(String resolvedUrl, HashMap<String, String> headers, String error) {
                if (generation != playAttemptGeneration || device == null) return;
                if (TextUtils.isEmpty(resolvedUrl)) {
                    LOG.i("cast-session skip source " + sourceLabel + ": " + error);
                    trySource(item, sources, sourceIndex + 1, automatic, generation);
                    return;
                }
                final String rendererUrl = makeRendererMediaUrl(resolvedUrl, headers);
                if (TextUtils.isEmpty(rendererUrl)) {
                    LOG.i("cast-session skip source " + sourceLabel + ": URL is only reachable on this device");
                    trySource(item, sources, sourceIndex + 1, automatic, generation);
                    return;
                }
                updateNotification("尝试" + sourceLabel + "：" + item.getTitle());
                if (device.getType() == CastDevice.TYPE_DLNA) {
                    CastSourceResolver.probeResolvedUrl(rendererUrl, headers,
                            new CastSourceResolver.ProbeCallback() {
                        @Override public void onProbed(boolean accessible, String detail) {
                            if (generation != playAttemptGeneration || device == null) return;
                            if (!accessible) {
                                LOG.i("cast-session source preflight failed " + sourceLabel + ": " + detail);
                                trySource(item, sources, sourceIndex + 1, automatic, generation);
                                return;
                            }
                            CastVideo video = new CastVideo(rendererUrl, item.getTitle(), headers, 0);
                            DLNACastManager.get().cast(device, video, new DLNACastManager.CastCallback() {
                                @Override public void onResult(boolean success, String msg) {
                                    if (generation != playAttemptGeneration) return;
                                    if (success) {
                                        paused = false;
                                        activeSourceIndex = sourceIndex;
                                        activeResolvedUrl = rendererUrl;
                                        currentEpisodeEnded = false;
                                        lastAutoAdvanceHandledIndex = -1;
                                        startPlaybackMonitorForCurrentItem();
                                        updateNotification("正在播放：" + item.getTitle());
                                        savePersistedSession();
                                        renderOverlay();
                                        LOG.i("cast-session source selected " + sourceLabel + " for " + item.getTitle());
                                    } else {
                                        LOG.i("cast-session source failed " + sourceLabel + ": " + msg);
                                        trySource(item, sources, sourceIndex + 1, automatic, generation);
                                    }
                                }
                            });
                        }
                    });
                } else {
                    CastSource resolvedSource = new CastSource(rendererUrl, headers, sourceLabel);
                    pushToTvBox(item, resolvedSource, new PushCallback() {
                        @Override public void onResult(boolean success, String errorText) {
                            if (generation != playAttemptGeneration) return;
                            if (success) {
                                paused = false;
                                activeSourceIndex = sourceIndex;
                                activeResolvedUrl = rendererUrl;
                                currentEpisodeEnded = false;
                                lastAutoAdvanceHandledIndex = -1;
                                preloadNextEpisode();
                                updateNotification("已推送：" + item.getTitle() + "（接收端未提供自动结束事件）");
                                savePersistedSession();
                            } else {
                                LOG.i("cast-session TVBox source failed " + sourceLabel + ": " + errorText);
                                trySource(item, sources, sourceIndex + 1, automatic, generation);
                            }
                        }
                    });
                }
            }
        });
    }

    private void startPlaybackMonitorForCurrentItem() {
        if (device == null || device.getType() != CastDevice.TYPE_DLNA) return;
        final int expectedQueueIndex = currentIndex;
        final String expectedUrl = activeResolvedUrl;
        final int generation = ++monitorCallbackGeneration;
        final long expectedStartPositionMs = monitorExpectedStartPositionMs;
        monitorExpectedStartPositionMs = 0L;
        DLNACastManager.get().startPlaybackMonitor(device, expectedUrl, expectedStartPositionMs,
                new DLNACastManager.PlaybackEndListener() {
            @Override public void onPlaybackEnded() {
                if (generation != monitorCallbackGeneration || expectedQueueIndex != currentIndex) return;
                if (currentEpisodeEnded || lastAutoAdvanceHandledIndex == expectedQueueIndex) {
                    LOG.i("cast-session duplicate/stale end callback ignored queueIndex=" + expectedQueueIndex);
                    return;
                }
                currentEpisodeEnded = true;
                lastAutoAdvanceHandledIndex = expectedQueueIndex;
                LOG.i("cast-session natural end consumed exactly once queueIndex=" + expectedQueueIndex
                        + " nextIndex=" + (expectedQueueIndex + 1));
                if (autoPlay) {
                    onCurrentEpisodeEnded();
                } else {
                    updateNotification("当前集播放结束");
                }
            }
            @Override public void onPlaybackError(String state) {
                if (generation != monitorCallbackGeneration || expectedQueueIndex != currentIndex) return;
                retryCurrentEpisodeOnNextSource(state);
            }
        });
        ensureNextEpisodePreload();
    }

    private void onCurrentEpisodeEnded() {
        if (preloadedNextEpisode != null && preloadedNextEpisode.queueIndex == currentIndex + 1) {
            playPreloadedNextEpisode();
        } else if (preloadFinished) {
            stopSessionWithMessage(preloadFailed
                    ? "下一集的所有线路均无法预加载，已结束投屏"
                    : "没有下一集，已结束投屏");
        } else {
            // The current video can end before slow source resolution/probing completes.
            // Keep the session alive and wait; never jump to a later episode.
            updateNotification("当前集已结束，正在完成下一集预加载…");
        }
    }

    private void ensureNextEpisodePreload() {
        if (!autoPlay || device == null || currentIndex < 0) return;
        int nextIndex = currentIndex + 1;
        if (preloadTargetIndex == nextIndex && (preloadInProgress || preloadFinished)) return;
        preloadNextEpisode();
    }

    private void preloadNextEpisode() {
        if (!autoPlay || device == null) return;
        final int targetIndex = currentIndex + 1;
        if (preloadTargetIndex == targetIndex && (preloadInProgress || preloadFinished)) return;
        invalidatePreload();
        preloadTargetIndex = targetIndex;
        preloadInProgress = true;
        preloadFinished = false;
        preloadFailed = false;
        preloadNoNext = false;
        preloadSourceOrder.clear();
        preloadedNextEpisode = null;

        if (targetIndex < 0 || targetIndex >= queue.size()) {
            preloadNoNext = true;
            finishNextEpisodePreloadFailure("队列中没有下一集");
            return;
        }
        final CastQueueItem nextItem = queue.get(targetIndex);
        final List<CastSource> sources = nextItem.getSources();
        if (sources.isEmpty()) {
            finishNextEpisodePreloadFailure("下一集没有配置可用线路：" + nextItem.getTitle());
            return;
        }
        buildPreloadSourceOrder(nextItem, sources);
        final int generation = preloadGeneration;
        LOG.i("cast-session preload immediate-next only index=" + targetIndex + " title="
                + nextItem.getTitle() + " sourceCount=" + sources.size()
                + " sourceOrder=" + preloadSourceOrder.toString());
        updateNotification("正在预加载下一集：" + nextItem.getTitle());
        attemptPreloadSource(nextItem, sources, 0, generation, targetIndex);
    }

    /** Put the currently active source first, then try each other source exactly once. */
    private void buildPreloadSourceOrder(CastQueueItem nextItem, List<CastSource> sources) {
        preloadSourceOrder.clear();
        if (sources == null || sources.isEmpty()) return;
        CastSource active = null;
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            List<CastSource> currentSources = queue.get(currentIndex).getSources();
            if (activeSourceIndex >= 0 && activeSourceIndex < currentSources.size()) {
                active = currentSources.get(activeSourceIndex);
            }
        }
        int preferred = -1;
        if (active != null) {
            for (int i = 0; i < sources.size(); i++) {
                CastSource candidate = sources.get(i);
                if (!TextUtils.isEmpty(active.getSourceKey())
                        && active.getSourceKey().equals(candidate.getSourceKey())) {
                    preferred = i;
                    break;
                }
            }
            if (preferred < 0 && !TextUtils.isEmpty(active.getSourceName())) {
                for (int i = 0; i < sources.size(); i++) {
                    if (active.getSourceName().equals(sources.get(i).getSourceName())) {
                        preferred = i;
                        break;
                    }
                }
            }
        }
        if (preferred >= 0) preloadSourceOrder.add(preferred);
        for (int i = 0; i < sources.size(); i++) {
            if (i != preferred) preloadSourceOrder.add(i);
        }
    }

    private void attemptPreloadSource(final CastQueueItem item, final List<CastSource> sources,
                                      final int sourceOrderPosition, final int generation,
                                      final int targetIndex) {
        if (generation != preloadGeneration || targetIndex != currentIndex + 1
                || !preloadInProgress || device == null) return;
        if (sourceOrderPosition >= preloadSourceOrder.size()) {
            finishNextEpisodePreloadFailure("下一集所有线路均解析或探测失败：" + item.getTitle());
            return;
        }
        final int sourceIndex = preloadSourceOrder.get(sourceOrderPosition);
        final CastSource source = sources.get(sourceIndex);
        final String label = TextUtils.isEmpty(source.getSourceName())
                ? "线路 " + (sourceIndex + 1) : source.getSourceName();
        CastSourceResolver.resolve(source, new CastSourceResolver.Callback() {
            @Override public void onResolved(final String resolvedUrl, final HashMap<String, String> headers,
                                             String error) {
                if (generation != preloadGeneration || targetIndex != currentIndex + 1
                        || !preloadInProgress) return;
                if (TextUtils.isEmpty(resolvedUrl)) {
                    LOG.i("cast-session preload resolve failed episode=" + item.getTitle()
                            + " source=" + label + " reason=" + error);
                    attemptPreloadSource(item, sources, sourceOrderPosition + 1, generation, targetIndex);
                    return;
                }
                final String rendererUrl = makeRendererMediaUrl(resolvedUrl, headers);
                if (TextUtils.isEmpty(rendererUrl)) {
                    LOG.i("cast-session preload rejected local-only URL episode=" + item.getTitle()
                            + " source=" + label);
                    attemptPreloadSource(item, sources, sourceOrderPosition + 1, generation, targetIndex);
                    return;
                }
                CastSourceResolver.probeResolvedUrl(rendererUrl, headers,
                        new CastSourceResolver.ProbeCallback() {
                    @Override public void onProbed(boolean accessible, String detail) {
                        if (generation != preloadGeneration || targetIndex != currentIndex + 1
                                || !preloadInProgress) return;
                        if (!accessible) {
                            LOG.i("cast-session preload probe failed episode=" + item.getTitle()
                                    + " source=" + label + " reason=" + detail);
                            attemptPreloadSource(item, sources, sourceOrderPosition + 1, generation, targetIndex);
                            return;
                        }
                        preloadedNextEpisode = new PreloadedEpisode(targetIndex, sourceIndex,
                                rendererUrl, headers, label, new ArrayList<>(preloadSourceOrder));
                        preloadInProgress = false;
                        preloadFinished = true;
                        preloadFailed = false;
                        LOG.i("cast-session next episode preloaded index=" + targetIndex
                                + " title=" + item.getTitle() + " source=" + label
                                + " probe=" + detail);
                        if (currentEpisodeEnded) playPreloadedNextEpisode();
                        else updateNotification("下一集已预加载：" + item.getTitle());
                    }
                });
            }
        });
    }

    private void finishNextEpisodePreloadFailure(String reason) {
        preloadInProgress = false;
        preloadFinished = true;
        preloadFailed = !preloadNoNext;
        preloadSourceOrder.clear();
        preloadedNextEpisode = null;
        LOG.e("cast-session next episode preload exhausted: " + reason);
        if (currentEpisodeEnded) {
            stopSessionWithMessage(preloadNoNext ? "已经播放到最后一集，投屏已结束"
                    : "下一集所有线路均不可用，已结束投屏");
        } else {
            updateNotification("下一集所有线路预加载失败；当前集结束后停止投屏");
        }
    }

    private void playPreloadedNextEpisode() {
        final PreloadedEpisode prepared = preloadedNextEpisode;
        if (!currentEpisodeEnded || prepared == null || prepared.queueIndex != currentIndex + 1
                || device == null || prepared.queueIndex < 0 || prepared.queueIndex >= queue.size()) {
            LOG.i("cast-session refused non-adjacent preloaded item currentIndex=" + currentIndex
                    + " preparedIndex=" + (prepared == null ? -1 : prepared.queueIndex)
                    + " ended=" + currentEpisodeEnded);
            return;
        }

        // Consume the prepared item before issuing network commands. Duplicate end events or
        // concurrent callbacks cannot start the same next episode twice.
        preloadedNextEpisode = null;
        preloadFinished = false;
        preloadInProgress = false;
        final CastQueueItem item = queue.get(prepared.queueIndex);
        final List<CastSource> sources = item.getSources();
        final int generation = ++playAttemptGeneration;
        DLNACastManager.get().stopPlaybackMonitor();
        monitorCallbackGeneration++;
        invalidatePreload();
        currentIndex = prepared.queueIndex;
        activeSourceIndex = prepared.sourceIndex;
        activeResolvedUrl = prepared.url;
        monitorExpectedStartPositionMs = 0L;
        currentEpisodeEnded = false;
        paused = false;
        savePersistedSession();
        renderOverlay();
        updateNotification("自动播放下一集：" + item.getTitle());
        LOG.i("cast-session auto-advance exactly-one index=" + currentIndex
                + " title=" + item.getTitle() + " preparedSource=" + prepared.sourceName);

        CastVideo video = new CastVideo(prepared.url, item.getTitle(), prepared.headers, 0L);
        DLNACastManager.get().cast(device, video, new DLNACastManager.CastCallback() {
            @Override public void onResult(boolean success, String msg) {
                if (generation != playAttemptGeneration || device == null) return;
                if (success) {
                    activeResolvedUrl = prepared.url;
                    activeSourceIndex = prepared.sourceIndex;
                    updateNotification("正在播放：" + item.getTitle());
                    savePersistedSession();
                    startPlaybackMonitorForCurrentItem();
                    renderOverlay();
                } else {
                    LOG.i("cast-session preloaded URL was rejected by renderer: " + msg
                            + "; try remaining preflighted source order for same episode only");
                    int selectedOrderPosition = prepared.sourceOrder.indexOf(prepared.sourceIndex);
                    tryPreloadedFallback(item, sources, prepared.sourceOrder,
                            Math.max(0, selectedOrderPosition + 1), generation);
                }
            }
        });
    }

    /**
     * If the renderer rejects a source that passed phone-side preflight, continue with the
     * remaining sources in the exact same per-episode order. This method never changes queueIndex.
     */
    private void tryPreloadedFallback(final CastQueueItem item, final List<CastSource> sources,
                                      final ArrayList<Integer> sourceOrder, final int orderPosition,
                                      final int generation) {
        if (generation != playAttemptGeneration || device == null || currentIndex < 0
                || currentIndex >= queue.size() || item != queue.get(currentIndex)) return;
        if (sourceOrder == null || orderPosition >= sourceOrder.size()) {
            LOG.e("cast-session every preloaded source rejected for the same episode: " + item.getTitle());
            stopSessionWithMessage("下一集所有线路均无法加载，已结束投屏");
            return;
        }
        final int sourceIndex = sourceOrder.get(orderPosition);
        if (sourceIndex < 0 || sourceIndex >= sources.size()) {
            tryPreloadedFallback(item, sources, sourceOrder, orderPosition + 1, generation);
            return;
        }
        final CastSource source = sources.get(sourceIndex);
        final String label = TextUtils.isEmpty(source.getSourceName())
                ? "线路 " + (sourceIndex + 1) : source.getSourceName();
        updateNotification("下一集备用线路加载中：" + label);
        CastSourceResolver.resolve(source, new CastSourceResolver.Callback() {
            @Override public void onResolved(String resolvedUrl, HashMap<String, String> headers, String error) {
                if (generation != playAttemptGeneration || device == null) return;
                if (TextUtils.isEmpty(resolvedUrl)) {
                    LOG.i("cast-session next-episode fallback resolve failed source=" + label + " reason=" + error);
                    tryPreloadedFallback(item, sources, sourceOrder, orderPosition + 1, generation);
                    return;
                }
                final String rendererUrl = makeRendererMediaUrl(resolvedUrl, headers);
                if (TextUtils.isEmpty(rendererUrl)) {
                    LOG.i("cast-session next-episode fallback rejected local-only URL source=" + label);
                    tryPreloadedFallback(item, sources, sourceOrder, orderPosition + 1, generation);
                    return;
                }
                CastSourceResolver.probeResolvedUrl(rendererUrl, headers,
                        new CastSourceResolver.ProbeCallback() {
                    @Override public void onProbed(boolean accessible, String detail) {
                        if (generation != playAttemptGeneration || device == null) return;
                        if (!accessible) {
                            LOG.i("cast-session next-episode fallback preflight failed source=" + label
                                    + " reason=" + detail);
                            tryPreloadedFallback(item, sources, sourceOrder, orderPosition + 1, generation);
                            return;
                        }
                        CastVideo video = new CastVideo(rendererUrl, item.getTitle(), headers, 0L);
                        DLNACastManager.get().cast(device, video, new DLNACastManager.CastCallback() {
                            @Override public void onResult(boolean success, String message) {
                                if (generation != playAttemptGeneration || device == null) return;
                                if (!success) {
                                    LOG.i("cast-session next-episode fallback renderer rejected source=" + label
                                            + " reason=" + message);
                                    tryPreloadedFallback(item, sources, sourceOrder, orderPosition + 1, generation);
                                    return;
                                }
                                activeSourceIndex = sourceIndex;
                                activeResolvedUrl = rendererUrl;
                                currentEpisodeEnded = false;
                                lastAutoAdvanceHandledIndex = -1;
                                monitorExpectedStartPositionMs = 0L;
                                paused = false;
                                updateNotification("正在播放：" + item.getTitle() + "（" + label + "）");
                                savePersistedSession();
                                startPlaybackMonitorForCurrentItem();
                                renderOverlay();
                                LOG.i("cast-session next episode loaded from fallback source=" + label
                                        + " index=" + currentIndex + " url=" + rendererUrl);
                            }
                        });
                    }
                });
            }
        });
    }

    private void invalidatePreload() {
        preloadGeneration++;
        preloadTargetIndex = -1;
        preloadInProgress = false;
        preloadFinished = false;
        preloadFailed = false;
        preloadNoNext = false;
        preloadSourceOrder.clear();
        preloadedNextEpisode = null;
    }

    private void stopSessionWithMessage(String message) {
        if (!TextUtils.isEmpty(message)) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            updateNotification(message);
        }
        stopSession();
    }

    private void retryCurrentEpisodeOnNextSource(String rendererState) {
        if (device == null || queue.isEmpty() || currentIndex < 0 || currentIndex >= queue.size()) return;
        CastQueueItem item = queue.get(currentIndex);
        List<CastSource> sources = item.getSources();
        int nextSource = activeSourceIndex + 1;
        LOG.i("cast-session renderer error=" + rendererState + "; retry current episode source=" + nextSource);
        DLNACastManager.get().stopPlaybackMonitor();
        monitorCallbackGeneration++;
        if (nextSource >= sources.size()) {
            updateNotification("当前线路播放失败，已无可用备用线路");
            return;
        }
        int generation = ++playAttemptGeneration;
        paused = false;
        updateNotification("播放异常，正在自动切换线路");
        trySource(item, sources, nextSource, false, generation);
    }

    private void pushToTvBox(CastQueueItem item, CastSource source, final PushCallback callback) {
        try {
            String url = source.getUrl();
            HashMap<String, String> headers = source.getHeaders();
            if (headers != null && !headers.isEmpty()) {
                url += "@Headers=" + URLEncoder.encode(new JSONObject(headers).toString(), "UTF-8") + "@";
            }
            Map<String, String> params = new HashMap<>();
            params.put("do", "push");
            params.put("url", url);
            com.github.tvbox.osc.player.thirdparty.RemoteTVBox.post("http://" + device.getId() + "/action", params,
                    new okhttp3.Callback() {
                        @Override public void onFailure(Call call, java.io.IOException error) {
                            mainHandler.post(new Runnable() { @Override public void run() { callback.onResult(false, error.getMessage()); }});
                        }
                        @Override public void onResponse(Call call, Response response) throws java.io.IOException {
                            boolean ok;
                            try { ok = response.body() != null && "ok".equalsIgnoreCase(response.body().string().trim()); }
                            finally { response.close(); }
                            final boolean result = ok;
                            mainHandler.post(new Runnable() { @Override public void run() { callback.onResult(result, result ? "" : "TVBox拒绝推送"); }});
                        }
                    });
        } catch (Throwable error) {
            callback.onResult(false, error.getMessage());
        }
    }

    private void togglePlayback() {
        if (device == null) return;
        if (device.getType() != CastDevice.TYPE_DLNA) {
            Toast.makeText(this, "当前 TVBox 推送接口不支持远程暂停/继续", Toast.LENGTH_SHORT).show();
            updateNotification("TVBox协议不提供暂停/继续命令");
            return;
        }
        DLNACastManager.CastCallback callback = new DLNACastManager.CastCallback() {
            @Override public void onResult(boolean success, String msg) {
                if (success) {
                    paused = !paused;
                    if (paused) {
                        DLNACastManager.get().stopPlaybackMonitor();
                        monitorCallbackGeneration++;
                    }
                    updateNotification(paused ? "已暂停" : "继续播放");
                    if (!paused) {
                        monitorExpectedStartPositionMs = -1L;
                        startPlaybackMonitorForCurrentItem();
                    }
                    savePersistedSession();
                    renderOverlay();
                } else {
                    updateNotification("播放控制失败：" + msg);
                }
            }
        };
        if (paused) DLNACastManager.get().resume(device, callback);
        else DLNACastManager.get().pause(device, callback);
    }

    private void updateNotification() { updateNotification(null); }

    private void updateNotification(String status) {
        if (device == null || queue.isEmpty()) return;
        String title = queue.get(Math.max(0, Math.min(currentIndex, queue.size() - 1))).getTitle();
        String line = status == null ? "投屏到 " + device.getName() : status;
        Notification notification = buildNotification(line);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, notification);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 30260, open, pendingFlags());
        String title = "MBox 投屏";
        if (device != null && !queue.isEmpty()) {
            title = queue.get(Math.max(0, Math.min(currentIndex, queue.size() - 1))).getTitle();
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text == null ? "投屏会话运行中" : text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(android.R.drawable.ic_media_previous, "上一集", servicePending(ACTION_PREVIOUS, 30261))
                .addAction(paused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause,
                        paused ? "继续" : "暂停", servicePending(ACTION_TOGGLE, 30262))
                .addAction(android.R.drawable.ic_media_next, "下一集", servicePending(ACTION_NEXT, 30263))
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "结束投屏", servicePending(ACTION_STOP, 30264));
        return builder.build();
    }

    private PendingIntent servicePending(String action, int requestCode) {
        Intent intent = new Intent(this, CastSessionService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, intent, pendingFlags());
    }

    private int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "投屏会话", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("投屏控制与自动连播状态");
        channel.setShowBadge(false);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    // ------------------------------- Floating controls

    private void renderOverlay() {
        if (windowManager == null) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return;
        try {
            if (overlayView != null) {
                try { windowManager.removeView(overlayView); } catch (Throwable ignored) { }
                overlayView = null;
            }
            overlayView = buildOverlayView();
            overlayView.setClickable(true);
            overlayView.setOnTouchListener((view, event) -> {
                if (event.getAction() == MotionEvent.ACTION_OUTSIDE && overlayState == 2) {
                    collapseOverlayToEdge("tap anywhere outside expanded cast controls");
                    return true;
                }
                if (overlayState == 2 && event.getAction() == MotionEvent.ACTION_DOWN) {
                    mainHandler.removeCallbacks(shrinkOverlay);
                    mainHandler.postDelayed(shrinkOverlay, 5000L);
                }
                return false;
            });
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int width = overlayState == 2 ? dp(260) : overlayState == 1 ? dp(112) : dp(48);
            int height = overlayState == 2 ? dp(180) : dp(48);
            if (overlayParams == null) {
                overlayParams = new WindowManager.LayoutParams();
                overlayParams.type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                overlayParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
                overlayParams.format = PixelFormat.TRANSLUCENT;
                overlayParams.gravity = Gravity.TOP | Gravity.START;
                overlayParams.x = Math.max(dp(4), dm.widthPixels - dp(56));
                overlayParams.y = Math.max(dp(80), dm.heightPixels / 3);
            }
            overlayParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            if (overlayState == 2) {
                // ACTION_OUTSIDE reaches this window while the tap continues to the app below it.
                // Therefore taps anywhere else on the screen collapse the expanded controller.
                overlayParams.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
            }
            overlayParams.width = width;
            overlayParams.height = height;
            if (overlayState == 0) {
                // 收缩态吸附到右侧边缘，避免从展开面板缩小时仍悬在屏幕中间。
                overlayParams.x = Math.max(dp(4), dm.widthPixels - width - dp(4));
            } else {
                overlayParams.x = Math.max(dp(4), Math.min(overlayParams.x, dm.widthPixels - width - dp(4)));
            }
            overlayParams.y = Math.max(dp(36), Math.min(overlayParams.y, dm.heightPixels - height - dp(36)));
            windowManager.addView(overlayView, overlayParams);
            if (overlayState != 0) {
                mainHandler.removeCallbacks(shrinkOverlay);
                mainHandler.postDelayed(shrinkOverlay, 5000L);
            }
        } catch (Throwable error) {
            LOG.e("cast overlay render failed: " + error.getMessage());
        }
    }

    private View buildOverlayView() {
        if (overlayState == 0) {
            TextView chip = bubbleText("投", 16, dp(48), dp(48));
            chip.setOnClickListener(v -> { overlayState = 1; renderOverlay(); });
            return chip;
        }
        if (overlayState == 1) {
            TextView bubble = bubbleText("投屏中", 13, dp(112), dp(48));
            bubble.setOnClickListener(v -> { overlayState = 2; renderOverlay(); });
            return bubble;
        }
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(8), dp(10), dp(8));
        panel.setBackground(roundBg(0xF2222730, dp(16), 0x665B9DFF));
        panel.setClickable(true);
        panel.setOnClickListener(v -> collapseOverlayToEdge("expanded-panel blank area tapped"));
        TextView heading = new TextView(this);
        heading.setText("投屏控制 · " + currentTitle());
        heading.setTextColor(0xFFFFFFFF);
        heading.setTextSize(12);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setMaxLines(1);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        panel.addView(heading, new LinearLayout.LayoutParams(-1, dp(34)));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(controlButton("上一集", () -> performAction(ACTION_PREVIOUS)), weightedButton());
        row.addView(controlButton(paused ? "继续" : "暂停", this::togglePlayback), weightedButton());
        row.addView(controlButton("下一集", () -> performAction(ACTION_NEXT)), weightedButton());
        panel.addView(row, new LinearLayout.LayoutParams(-1, dp(42)));
        TextView stop = controlButton("结束投屏", () -> performAction(ACTION_STOP));
        stop.setContentDescription("结束当前投屏会话并停止 DLNA 播放");
        stop.setBackground(roundBg(0xFF9B3038, dp(9), 0x66FF7A85));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(-1, dp(32));
        stopLp.topMargin = dp(7);
        panel.addView(stop, stopLp);
        TextView close = new TextView(this);
        close.setText("收起悬浮窗");
        close.setTextColor(0xFFB9C4D0);
        close.setTextSize(10);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> { overlayState = 0; renderOverlay(); });
        panel.addView(close, new LinearLayout.LayoutParams(-1, dp(26)));
        return panel;
    }

    private TextView bubbleText(String text, int textSize, int width, int height) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(0xFFFFFFFF);
        view.setTextSize(textSize);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setBackground(roundBg(0xEE2563EB, height / 2, 0x995B9DFF));
        view.setElevation(dp(6));
        return view;
    }

    private TextView controlButton(String text, Runnable action) {
        TextView button = new TextView(this);
        button.setText(text);
        button.setTextColor(0xFFFFFFFF);
        button.setTextSize(11);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setGravity(Gravity.CENTER);
        button.setBackground(roundBg(0xFF394452, dp(9), 0x335B9DFF));
        button.setOnClickListener(v -> {
            action.run();
            collapseOverlayToEdge("floating control tapped");
        });
        return button;
    }

    private LinearLayout.LayoutParams weightedButton() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        return lp;
    }

    private GradientDrawable roundBg(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private String currentTitle() {
        if (queue.isEmpty()) return "投屏中";
        return queue.get(Math.max(0, Math.min(currentIndex, queue.size() - 1))).getTitle();
    }

    private void performAction(String action) {
        if (ACTION_NEXT.equals(action)) playIndex(currentIndex + 1, false);
        else if (ACTION_PREVIOUS.equals(action)) playIndex(currentIndex - 1, false);
        else if (ACTION_STOP.equals(action)) {
            stopSession();
        }
    }

    private void collapseOverlayToEdge(String reason) {
        if (overlayView == null || overlayState == 0 || stopping || stopFinalized) return;
        mainHandler.removeCallbacks(shrinkOverlay);
        overlayState = 0;
        LOG.i("cast overlay collapsed: " + reason);
        renderOverlay();
    }

    private void savePersistedSession() {
        if (device == null || queue == null || queue.isEmpty()) return;
        try {
            JSONObject root = new JSONObject();
            root.put("deviceType", device.getType());
            root.put("deviceId", device.getId());
            root.put("deviceName", device.getName());
            root.put("deviceLocalAddress", device.getLocalAddress());
            root.put("currentIndex", currentIndex);
            root.put("activeSourceIndex", activeSourceIndex);
            root.put("activeResolvedUrl", activeResolvedUrl == null ? "" : activeResolvedUrl);
            root.put("autoPlay", autoPlay);
            root.put("paused", paused);
            org.json.JSONArray queueJson = new org.json.JSONArray();
            for (CastQueueItem item : queue) {
                JSONObject itemJson = new JSONObject();
                itemJson.put("title", item.getTitle());
                org.json.JSONArray sourcesJson = new org.json.JSONArray();
                for (CastSource source : item.getSources()) {
                    JSONObject sourceJson = new JSONObject();
                    sourceJson.put("url", source.getUrl());
                    sourceJson.put("sourceName", source.getSourceName());
                    sourceJson.put("sourceKey", source.getSourceKey());
                    sourceJson.put("playFlag", source.getPlayFlag());
                    sourceJson.put("resolved", source.isResolved());
                    sourceJson.put("headers", new JSONObject(source.getHeaders()));
                    sourcesJson.put(sourceJson);
                }
                itemJson.put("sources", sourcesJson);
                queueJson.put(itemJson);
            }
            root.put("queue", queueJson);
            getSharedPreferences("cast_session", Context.MODE_PRIVATE).edit()
                    .putString("session_json", root.toString()).apply();
        } catch (Throwable error) {
            LOG.e("cast-session persist failed: " + error.getMessage());
        }
    }

    private void restorePersistedSession() {
        try {
            String raw = getSharedPreferences("cast_session", Context.MODE_PRIVATE)
                    .getString("session_json", "");
            if (TextUtils.isEmpty(raw)) {
                stopForeground(true);
                stopSelf();
                return;
            }
            JSONObject root = new JSONObject(raw);
            device = new CastDevice(root.optInt("deviceType", CastDevice.TYPE_DLNA),
                    root.optString("deviceId", ""), root.optString("deviceName", "DLNA"),
                    root.optString("deviceLocalAddress", ""));
            currentIndex = root.optInt("currentIndex", 0);
            activeSourceIndex = root.optInt("activeSourceIndex", 0);
            activeResolvedUrl = root.optString("activeResolvedUrl", "");
            monitorExpectedStartPositionMs = -1L; // restored session may already be mid-track
            autoPlay = root.optBoolean("autoPlay", false);
            paused = root.optBoolean("paused", false);
            queue.clear();
            org.json.JSONArray queueJson = root.optJSONArray("queue");
            if (queueJson != null) {
                for (int i = 0; i < queueJson.length(); i++) {
                    JSONObject itemJson = queueJson.optJSONObject(i);
                    if (itemJson == null) continue;
                    ArrayList<CastSource> sources = new ArrayList<>();
                    org.json.JSONArray sourcesJson = itemJson.optJSONArray("sources");
                    if (sourcesJson != null) {
                        for (int j = 0; j < sourcesJson.length(); j++) {
                            JSONObject sourceJson = sourcesJson.optJSONObject(j);
                            if (sourceJson == null) continue;
                            HashMap<String, String> headers = new HashMap<>();
                            JSONObject headerJson = sourceJson.optJSONObject("headers");
                            if (headerJson != null) {
                                java.util.Iterator<String> keys = headerJson.keys();
                                while (keys.hasNext()) {
                                    String key = keys.next();
                                    headers.put(key, headerJson.optString(key, ""));
                                }
                            }
                            sources.add(new CastSource(sourceJson.optString("url", ""), headers,
                                    sourceJson.optString("sourceName", ""),
                                    sourceJson.optString("sourceKey", ""),
                                    sourceJson.optString("playFlag", ""),
                                    sourceJson.optBoolean("resolved", false)));
                        }
                    }
                    queue.add(new CastQueueItem(itemJson.optString("title", ""), sources));
                }
            }
            if (device.getId().isEmpty() || queue.isEmpty()) {
                getSharedPreferences("cast_session", Context.MODE_PRIVATE).edit().remove("session_json").apply();
                stopForeground(true);
                stopSelf();
                return;
            }
            currentIndex = Math.max(0, Math.min(currentIndex, queue.size() - 1));
            castActive = true;
            acquireCastKeepAliveLocks();
            overlayState = 1;
            renderOverlay();
            updateNotification("投屏会话已恢复：" + device.getName());
            if (device.getType() == CastDevice.TYPE_DLNA) {
                DLNACastManager.get().init(this);
                startPlaybackMonitorForCurrentItem();
            } else if (autoPlay) {
                preloadNextEpisode();
                LOG.i("cast-session restored: TVBox endpoint does not report playback completion");
            }
        } catch (Throwable error) {
            LOG.e("cast-session restore failed: " + error.getMessage());
            getSharedPreferences("cast_session", Context.MODE_PRIVATE).edit().remove("session_json").apply();
            stopForeground(true);
            stopSelf();
        }
    }

    private void stopSession() {
        if (stopping || stopFinalized) return;
        stopping = true;
        castActive = false;
        mainHandler.removeCallbacks(shrinkOverlay);
        invalidatePreload();
        DLNACastManager.get().stopPlaybackMonitor();
        if (device != null && device.getType() == CastDevice.TYPE_DLNA) {
            updateNotification("正在向接收设备发送停止命令");
            final boolean[] finished = {false};
            Runnable finish = new Runnable() {
                @Override public void run() {
                    if (finished[0]) return;
                    finished[0] = true;
                    finalizeStopSession();
                }
            };
            DLNACastManager.get().stop(device, new DLNACastManager.CastCallback() {
                @Override public void onResult(boolean success, String msg) {
                    if (!success) LOG.i("cast-session remote stop was not acknowledged: " + msg);
                    finish.run();
                }
            });
            mainHandler.postDelayed(finish, 1800L);
        } else {
            // TVBox's documented /action API in this project only supports do=push; there is no
            // verified remote-stop command, so this ends MBox controls/session locally.
            finalizeStopSession();
        }
    }

    private void finalizeStopSession() {
        if (stopFinalized) return;
        stopFinalized = true;
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Throwable ignored) { }
            overlayView = null;
        }
        CastDevice oldDevice = device;
        getSharedPreferences("cast_session", Context.MODE_PRIVATE).edit().remove("session_json").apply();
        stopForeground(true);
        releaseCastKeepAliveLocks();
        if (oldDevice != null && oldDevice.getType() == CastDevice.TYPE_DLNA) {
            try { DLNACastManager.get().release(this); } catch (Throwable ignored) { }
        }
        stopSelf();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (castActive && !stopping && !stopFinalized) {
            savePersistedSession();
            acquireCastKeepAliveLocks();
            LOG.i("cast-session task removed; keeping foreground cast session and auto-play monitor alive");
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        LOG.i("cast-session service onDestroy castActive=" + castActive
                + " stopping=" + stopping + " stopFinalized=" + stopFinalized);
        releaseCastKeepAliveLocks();
        mainHandler.removeCallbacksAndMessages(null);
        invalidatePreload();
        if (overlayView != null && windowManager != null) {
            try { windowManager.removeView(overlayView); } catch (Throwable ignored) { }
            overlayView = null;
        }
        DLNACastManager.get().stopPlaybackMonitor();
        if (device != null && device.getType() == CastDevice.TYPE_DLNA) {
            try { DLNACastManager.get().release(this); } catch (Throwable ignored) { }
        }
        super.onDestroy();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    @Nullable @Override public IBinder onBind(Intent intent) { return null; }

    private interface PushCallback { void onResult(boolean success, String error); }

    private static class PendingSession {
        CastDevice device;
        ArrayList<CastQueueItem> queue;
        int currentIndex;
        int activeSourceIndex;
        boolean autoPlay;
        String initialResolvedUrl;
        long initialPositionMs;
    }

    private static class PreloadedEpisode {
        final int queueIndex;
        final int sourceIndex;
        final String url;
        final HashMap<String, String> headers;
        final String sourceName;
        final ArrayList<Integer> sourceOrder;
        PreloadedEpisode(int queueIndex, int sourceIndex, String url,
                         HashMap<String, String> headers, String sourceName,
                         ArrayList<Integer> sourceOrder) {
            this.queueIndex = queueIndex;
            this.sourceIndex = sourceIndex;
            this.url = url == null ? "" : url;
            this.headers = headers == null ? new HashMap<String, String>() : new HashMap<>(headers);
            this.sourceName = sourceName == null ? "" : sourceName;
            this.sourceOrder = sourceOrder == null ? new ArrayList<Integer>() : new ArrayList<>(sourceOrder);
        }
    }
}

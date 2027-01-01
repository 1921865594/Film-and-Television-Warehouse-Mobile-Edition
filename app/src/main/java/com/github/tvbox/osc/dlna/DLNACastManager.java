package com.github.tvbox.osc.dlna;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.github.tvbox.osc.util.LOG;

import org.fourthline.cling.android.AndroidUpnpService;
import org.fourthline.cling.controlpoint.ControlPoint;
import org.fourthline.cling.model.action.ActionInvocation;
import org.fourthline.cling.model.message.UpnpResponse;
import org.fourthline.cling.model.message.header.STAllHeader;
import org.fourthline.cling.model.meta.RemoteDevice;
import org.fourthline.cling.model.meta.RemoteService;
import org.fourthline.cling.model.types.UDADeviceType;
import org.fourthline.cling.model.types.UDAServiceType;
import org.fourthline.cling.registry.DefaultRegistryListener;
import org.fourthline.cling.registry.Registry;
import org.fourthline.cling.support.avtransport.callback.Play;
import org.fourthline.cling.support.avtransport.callback.Pause;
import org.fourthline.cling.support.avtransport.callback.GetPositionInfo;
import org.fourthline.cling.support.avtransport.callback.GetTransportInfo;
import org.fourthline.cling.support.avtransport.callback.Seek;
import org.fourthline.cling.support.avtransport.callback.SetAVTransportURI;
import org.fourthline.cling.support.avtransport.callback.Stop;
import org.fourthline.cling.support.model.SeekMode;
import org.fourthline.cling.support.model.PositionInfo;
import org.fourthline.cling.support.model.TransportInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class DLNACastManager extends DefaultRegistryListener implements ServiceConnection {
    private static final UDADeviceType RENDERER_TYPE = new UDADeviceType("MediaRenderer", 1);
    private static final UDAServiceType AVT_TYPE = new UDAServiceType("AVTransport", 1);
    private static final DLNACastManager INSTANCE = new DLNACastManager();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, CastDevice> devices = new LinkedHashMap<>();
    private AndroidUpnpService upnpService;
    private DeviceListener deviceListener;
    private WifiManager.MulticastLock multicastLock;
    private boolean binding;
    private CastDevice monitoredDevice;
    private Runnable playbackMonitor;
    private PlaybackEndListener playbackEndListener;
    private boolean playbackEndReported;
    private int playbackMonitorFailures;
    private int playbackMonitorGeneration;
    private long playbackLastElapsedSeconds;
    private long playbackLastObservedElapsedSeconds;
    private long playbackLastDurationSeconds;
    private long playbackMonitorStartedAt;
    private long playbackLastPollAtMs;
    private long playbackExpectedInitialElapsedSeconds;
    private boolean playbackStartPositionConfirmed;
    private boolean playbackPositionUnsupported;
    private String playbackExpectedTrackUri;
    private boolean playbackTrackConfirmed;
    private boolean playbackSawProgress;
    private boolean playbackTrackMismatchLogged;
    private int playbackNearEndSamples;
    private boolean playbackSawPlaying;
    private long playbackPausedAt;
    private long playbackPausedDurationMs;
    private String playbackLastTransportState = "";

    public static DLNACastManager get() {
        return INSTANCE;
    }

    public void init(Context context) {
        if (upnpService != null || binding) {
            search();
            return;
        }
        Context appContext = context.getApplicationContext();
        acquireMulticastLock(appContext);
        binding = appContext.bindService(new Intent(context, DLNACastService.class), this, Context.BIND_AUTO_CREATE);
        if (!binding) releaseMulticastLock();
    }

    public void release(Context context) {
        stopPlaybackMonitor();
        try {
            if (upnpService != null) upnpService.getRegistry().removeListener(this);
            context.getApplicationContext().unbindService(this);
        } catch (Exception ignored) {
        }
        upnpService = null;
        binding = false;
        devices.clear();
        releaseMulticastLock();
    }

    private void acquireMulticastLock(Context context) {
        try {
            if (multicastLock != null && multicastLock.isHeld()) return;
            WifiManager wifiManager = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifiManager == null) return;
            multicastLock = wifiManager.createMulticastLock("tvbox_dlna_cast");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }

    public void setDeviceListener(DeviceListener listener) {
        this.deviceListener = listener;
    }

    public void search() {
        if (upnpService != null) {
            upnpService.getControlPoint().search(new STAllHeader());
            loadRegisteredDevices();
        }
    }

    public List<CastDevice> getDevices() {
        return new ArrayList<>(devices.values());
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        binding = false;
        upnpService = (AndroidUpnpService) service;
        upnpService.getRegistry().addListener(this);
        search();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        upnpService = null;
        binding = false;
    }

    @Override
    public void remoteDeviceAdded(Registry registry, RemoteDevice device) {
        if (device.getType().implementsVersion(RENDERER_TYPE)) addDevice(CastDevice.dlna(device));
    }

    @Override
    public void remoteDeviceRemoved(Registry registry, RemoteDevice device) {
        if (device.getType().implementsVersion(RENDERER_TYPE)) removeDevice(CastDevice.dlna(device));
    }

    private void loadRegisteredDevices() {
        if (upnpService == null) return;
        for (org.fourthline.cling.model.meta.Device device : upnpService.getRegistry().getDevices(RENDERER_TYPE)) {
            if (device instanceof RemoteDevice) addDevice(CastDevice.dlna((RemoteDevice) device));
        }
    }

    private void addDevice(final CastDevice device) {
        devices.put(device.getId(), device);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (deviceListener != null) deviceListener.onDeviceChanged();
            }
        });
    }

    private void removeDevice(final CastDevice device) {
        devices.remove(device.getId());
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (deviceListener != null) deviceListener.onDeviceChanged();
            }
        });
    }


    /**
     * Start polling the current DLNA track. A renderer may briefly return the previous track's
     * cached position after SetAVTransportURI/Play; the expected URI and a fresh progress sample
     * are therefore mandatory before an automatic end event can be emitted.
     */
    public void startPlaybackMonitor(final CastDevice device, final String expectedTrackUri,
                                     final PlaybackEndListener listener) {
        startPlaybackMonitor(device, expectedTrackUri, 0L, listener);
    }

    /**
     * expectedStartPositionMs is the requested initial seek position. -1 means this is a resume
     * of the same current track; 0 means a new episode must actually start near zero.
     */
    public void startPlaybackMonitor(final CastDevice device, final String expectedTrackUri,
                                     final long expectedStartPositionMs,
                                     final PlaybackEndListener listener) {
        stopPlaybackMonitor();
        if (device == null || device.getType() != CastDevice.TYPE_DLNA || listener == null) return;
        final int generation = ++playbackMonitorGeneration;
        monitoredDevice = device;
        playbackEndListener = listener;
        playbackEndReported = false;
        playbackMonitorFailures = 0;
        playbackLastElapsedSeconds = 0L;
        playbackLastObservedElapsedSeconds = -1L;
        playbackLastDurationSeconds = 0L;
        playbackMonitorStartedAt = SystemClock.elapsedRealtime();
        playbackLastPollAtMs = 0L;
        playbackExpectedInitialElapsedSeconds = expectedStartPositionMs < 0L
                ? -1L : expectedStartPositionMs / 1000L;
        playbackStartPositionConfirmed = false;
        playbackPositionUnsupported = false;
        playbackExpectedTrackUri = expectedTrackUri == null ? "" : expectedTrackUri.trim();
        playbackTrackConfirmed = false;
        playbackSawProgress = false;
        playbackTrackMismatchLogged = false;
        playbackNearEndSamples = 0;
        playbackSawPlaying = false;
        playbackPausedAt = 0L;
        playbackPausedDurationMs = 0L;
        playbackLastTransportState = "";
        LOG.i("dlna-cast monitor armed expected=" + safeTrackLabel(playbackExpectedTrackUri)
                + " expectedStartSeconds=" + playbackExpectedInitialElapsedSeconds
                + "; end detection requires confirmed TrackURI/start, observed PLAYING, and end-position or elapsed timeline");
        playbackMonitor = new Runnable() {
            @Override public void run() { pollPlaybackPosition(generation); }
        };
        // Give the renderer a moment to apply SetAVTransportURI before asking for position.
        mainHandler.postDelayed(playbackMonitor, 2500L);
    }

    public void stopPlaybackMonitor() {
        playbackMonitorGeneration++;
        if (playbackMonitor != null) mainHandler.removeCallbacks(playbackMonitor);
        playbackMonitor = null;
        monitoredDevice = null;
        playbackEndListener = null;
        playbackEndReported = false;
        playbackMonitorFailures = 0;
        playbackLastElapsedSeconds = 0L;
        playbackLastObservedElapsedSeconds = -1L;
        playbackLastDurationSeconds = 0L;
        playbackMonitorStartedAt = 0L;
        playbackLastPollAtMs = 0L;
        playbackExpectedInitialElapsedSeconds = 0L;
        playbackStartPositionConfirmed = false;
        playbackPositionUnsupported = false;
        playbackExpectedTrackUri = "";
        playbackTrackConfirmed = false;
        playbackSawProgress = false;
        playbackTrackMismatchLogged = false;
        playbackNearEndSamples = 0;
        playbackSawPlaying = false;
        playbackPausedAt = 0L;
        playbackPausedDurationMs = 0L;
        playbackLastTransportState = "";
    }

    private void pollPlaybackPosition(final int generation) {
        if (generation != playbackMonitorGeneration) return;
        long pollNow = SystemClock.elapsedRealtime();
        if (playbackLastPollAtMs > 0L) {
            long pollGap = pollNow - playbackLastPollAtMs;
            if (pollGap >= 8000L) {
                LOG.i("dlna-cast monitor poll gap detected gapMs=" + pollGap
                        + " likelyBackgroundSuspend=true; keepalive wakeLock is owned by CastSessionService");
            }
        }
        playbackLastPollAtMs = pollNow;
        final CastDevice device = monitoredDevice;
        final PlaybackEndListener listener = playbackEndListener;
        if (device == null || listener == null || playbackEndReported) return;
        ControlPoint control = upnpService == null ? null : upnpService.getControlPoint();
        final RemoteService service = findAVTransport(device);
        if (control == null || service == null) {
            scheduleNextPositionPoll(generation);
            return;
        }
        if (playbackPositionUnsupported) {
            pollTransportStatus(control, service, generation);
            return;
        }
        control.execute(new GetPositionInfo(service) {
            @Override public void received(ActionInvocation invocation, PositionInfo info) {
                if (generation != playbackMonitorGeneration || playbackEndReported
                        || monitoredDevice == null || !monitoredDevice.equals(device)) return;

                String reportedUri = info == null ? "" : safeString(info.getTrackURI());
                if (!isExpectedTrack(reportedUri)) {
                    if (!playbackTrackMismatchLogged) {
                        playbackTrackMismatchLogged = true;
                        LOG.i("dlna-cast ignore stale position: expected="
                                + safeTrackLabel(playbackExpectedTrackUri) + " reported="
                                + safeTrackLabel(reportedUri));
                    }
                    playbackNearEndSamples = 0;
                    // Some DLNA renderers clear TrackURI or replace it with an empty value
                    // immediately after natural completion. Do not return before reading
                    // GetTransportInfo, otherwise STOPPED can never reach the session owner.
                    pollTransportStatus(control, service, generation);
                    return;
                }

                if (!playbackTrackConfirmed) {
                    playbackTrackConfirmed = true;
                    playbackLastElapsedSeconds = 0L;
                    playbackLastDurationSeconds = 0L;
                    playbackSawProgress = false;
                    playbackNearEndSamples = 0;
                    LOG.i("dlna-cast current TrackURI confirmed: " + safeTrackLabel(reportedUri));
                }

                long duration = info == null ? 0L : info.getTrackDurationSeconds();
                long elapsed = info == null ? -1L : info.getTrackElapsedSeconds();
                playbackMonitorFailures = 0;
                if (duration > 0L && elapsed >= 0L) {
                    if (playbackLastDurationSeconds > 0L
                            && playbackLastDurationSeconds != duration) {
                        // A renderer may return the old track's duration/position briefly after
                        // SetAVTransportURI. A duration change always starts a new observation baseline.
                        playbackSawProgress = false;
                        playbackStartPositionConfirmed = false;
                        playbackNearEndSamples = 0;
                        playbackLastElapsedSeconds = 0L;
                        playbackLastObservedElapsedSeconds = -1L;
                        LOG.i("dlna-cast duration changed for confirmed TrackURI; reset position baseline");
                    }
                    playbackLastDurationSeconds = duration;
                    long age = SystemClock.elapsedRealtime() - playbackMonitorStartedAt;
                    long endMargin = Math.max(3L, Math.min(8L, duration / 100L));

                    if (playbackLastObservedElapsedSeconds < 0L) {
                        // First sample is only a baseline. A high position on a newly selected
                        // URI is usually the renderer's cached position from the previous item.
                        playbackLastObservedElapsedSeconds = elapsed;
                        playbackLastElapsedSeconds = elapsed;
                        playbackStartPositionConfirmed = isNearExpectedStart(elapsed, duration);
                        playbackSawProgress = playbackStartPositionConfirmed
                                && playbackExpectedInitialElapsedSeconds != 0L;
                        playbackNearEndSamples = 0;
                        LOG.i("dlna-cast position baseline established elapsed=" + elapsed
                                + " duration=" + duration + " startConfirmed=" + playbackStartPositionConfirmed
                                + " expectedStart=" + playbackExpectedInitialElapsedSeconds);
                    } else {
                        long previous = playbackLastObservedElapsedSeconds;
                        long delta = elapsed - previous;
                        if (delta < 0L) {
                            // A reset back near the requested start confirms that the new URI
                            // has replaced the old renderer timeline.
                            playbackLastObservedElapsedSeconds = elapsed;
                            playbackLastElapsedSeconds = elapsed;
                            playbackNearEndSamples = 0;
                            if (isNearExpectedStart(elapsed, duration)) {
                                playbackStartPositionConfirmed = true;
                                playbackSawProgress = false;
                                LOG.i("dlna-cast new-track position reset confirmed elapsed=" + elapsed);
                            } else {
                                playbackStartPositionConfirmed = false;
                                playbackSawProgress = false;
                                LOG.i("dlna-cast position reset outside expected start; continue waiting");
                            }
                        } else if (delta > 0L) {
                            playbackLastObservedElapsedSeconds = elapsed;
                            playbackLastElapsedSeconds = elapsed;
                            if (!playbackStartPositionConfirmed) {
                                if (isNearExpectedStart(elapsed, duration)) {
                                    playbackStartPositionConfirmed = true;
                                    playbackSawProgress = false;
                                    LOG.i("dlna-cast new-track start position confirmed elapsed=" + elapsed);
                                } else {
                                    // Do not let stale near-end positions count as a finished
                                    // episode, even when the renderer reports the new TrackURI.
                                    LOG.i("dlna-cast ignore stale/new-track position before start confirmation elapsed="
                                            + elapsed + " duration=" + duration
                                            + " expectedStart=" + playbackExpectedInitialElapsedSeconds
                                            + " track=" + safeTrackLabel(playbackExpectedTrackUri));
                                }
                            } else if (delta > 30L) {
                                playbackSawProgress = false;
                                playbackNearEndSamples = 0;
                                LOG.i("dlna-cast ignored discontinuous position jump delta=" + delta
                                        + " elapsed=" + elapsed + " duration=" + duration);
                            } else {
                                if (elapsed < duration - endMargin) {
                                    playbackSawProgress = true;
                                    playbackNearEndSamples = 0;
                                } else if (playbackSawProgress && age >= 12000L
                                        && elapsed >= Math.max(1L, duration - 2L)) {
                                    playbackNearEndSamples++;
                                } else {
                                    playbackNearEndSamples = 0;
                                }
                                if (playbackSawProgress && age >= 12000L && playbackNearEndSamples >= 2) {
                                    reportPlaybackEnded(generation, elapsed, duration, "advancing-position");
                                    return;
                                }
                            }
                        }
                        // Equal samples do not prove progress and cannot build the near-end counter.
                    }
                }

                control.execute(new GetTransportInfo(service) {
                    @Override public void received(ActionInvocation invocation, TransportInfo transportInfo) {
                        if (generation != playbackMonitorGeneration || playbackEndReported) return;
                        String state = transportInfo == null ? "" : String.valueOf(transportInfo.getCurrentTransportState());
                        if (!handleTransportState(generation, state)) {
                            scheduleNextPositionPoll(generation);
                        }
                    }
                    @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                        if (generation != playbackMonitorGeneration) return;
                        scheduleNextPositionPoll(generation);
                    }
                });
            }
            @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                if (generation != playbackMonitorGeneration) return;
                playbackMonitorFailures++;
                if (playbackMonitorFailures >= 3 && !playbackPositionUnsupported) {
                    playbackPositionUnsupported = true;
                    LOG.i("dlna-cast renderer has no usable GetPositionInfo; continue with transport-state and confirmed-duration monitoring");
                } else {
                    LOG.i("dlna-cast GetPositionInfo failed: " + formatResponse(operation, defaultMsg));
                }
                // Always read transport state after a position failure. Some renderers return
                // an error/empty position as soon as a track ends, but still report STOPPED.
                pollTransportStatus(control, service, generation);
            }
        });
    }

    /**
     * Observes transport state independently of GetPositionInfo. Natural completion is accepted
     * only after this exact TrackURI was confirmed, the renderer was seen PLAYING, and either
     * the reported position reached the end or the expected remaining timeline elapsed. The
     * latter handles renderers that freeze elapsed time on HLS streams.
     */
    private boolean handleTransportState(int generation, String state) {
        if (generation != playbackMonitorGeneration || playbackEndReported) return true;
        String normalized = state == null ? "" : state.toUpperCase(Locale.ROOT);
        if (!normalized.equals(playbackLastTransportState)) {
            playbackLastTransportState = normalized;
            LOG.i("dlna-cast transport state=" + ((state == null || state.trim().isEmpty()) ? "<empty>" : state)
                    + " trackConfirmed=" + playbackTrackConfirmed
                    + " elapsed=" + playbackLastElapsedSeconds
                    + " duration=" + playbackLastDurationSeconds);
        }
        long now = SystemClock.elapsedRealtime();
        if (normalized.contains("PAUSED")) {
            if (playbackPausedAt == 0L) playbackPausedAt = now;
            return false;
        }
        if (normalized.contains("PLAYING")) {
            if (playbackPausedAt > 0L) {
                playbackPausedDurationMs += Math.max(0L, now - playbackPausedAt);
                playbackPausedAt = 0L;
            }
            playbackSawPlaying = true;
            // A number of HLS renderers keep reporting PLAYING and freeze GetPositionInfo
            // on the final cached sample. Once the confirmed starting position's remaining
            // active-playback duration has elapsed, do not wait forever for STOPPED.
            if (isExpectedTimelineElapsed(activePlaybackAgeMs())) {
                reportPlaybackEnded(generation, playbackLastElapsedSeconds,
                        playbackLastDurationSeconds, "expected-duration-elapsed-while-playing");
                return true;
            }
            return false;
        }
        if (normalized.contains("ERROR") && playbackTrackConfirmed
                && activePlaybackAgeMs() > 8000L) {
            reportPlaybackError(generation, state);
            return true;
        }

        if (normalized.contains("STOPPED") || normalized.contains("NO_MEDIA_PRESENT")) {
            long age = activePlaybackAgeMs();
            if (isLikelyNaturalEnd(age)) {
                reportPlaybackEnded(generation, playbackLastElapsedSeconds, playbackLastDurationSeconds,
                        "transport-stopped-after-expected-duration");
                return true;
            }
        }
        return false;
    }

    private boolean isLikelyNaturalEnd(long ageMs) {
        if (!playbackTrackConfirmed || !playbackSawPlaying || !playbackStartPositionConfirmed
                || playbackLastDurationSeconds <= 0L) return false;

        long duration = playbackLastDurationSeconds;
        long positionMargin = Math.max(8L, Math.min(20L, duration / 100L));
        boolean positionAtEnd = playbackLastElapsedSeconds >= Math.max(1L, duration - positionMargin)
                || playbackNearEndSamples > 0;

        // A near-end position alone is not enough: some renderers retain a cached last
        // position after a user presses Stop. Require either the full expected active-play
        // window, or real progress plus a minimum observation window at the end.
        return isExpectedTimelineElapsed(ageMs)
                || (positionAtEnd && playbackSawProgress && ageMs >= 12000L);
    }

    private boolean isExpectedTimelineElapsed(long ageMs) {
        if (!playbackTrackConfirmed || !playbackStartPositionConfirmed || !playbackSawPlaying) return false;
        long duration = playbackLastDurationSeconds;
        long expectedStart = playbackExpectedInitialElapsedSeconds;
        if (duration <= 0L || expectedStart < 0L || expectedStart > duration) return false;
        long expectedRemaining = Math.max(0L, duration - expectedStart);
        // Allow a small renderer/seek scheduling tolerance, but never advance immediately
        // after a manual stop near the beginning of a long episode.
        long minimumAgeSeconds = Math.max(10L, expectedRemaining - 2L);
        return ageMs >= minimumAgeSeconds * 1000L;
    }

    private long activePlaybackAgeMs() {
        long now = SystemClock.elapsedRealtime();
        long paused = playbackPausedDurationMs;
        if (playbackPausedAt > 0L) paused += Math.max(0L, now - playbackPausedAt);
        return Math.max(0L, now - playbackMonitorStartedAt - paused);
    }

    private boolean isNearExpectedStart(long elapsedSeconds, long durationSeconds) {
        if (playbackExpectedInitialElapsedSeconds < 0L) return true; // explicit resume of same URI
        long tolerance;
        if (playbackExpectedInitialElapsedSeconds == 0L) {
            // A fresh auto-next episode must really restart near zero. Some renderers briefly
            // report the previous track's elapsed/duration after SetAVTransportURI; a broad
            // duration-derived tolerance can accidentally accept that stale timeline.
            tolerance = 12L;
        } else {
            tolerance = Math.max(5L, Math.min(20L, durationSeconds / 200L));
        }
        return Math.abs(elapsedSeconds - playbackExpectedInitialElapsedSeconds) <= tolerance;
    }

    private boolean isExpectedTrack(String reportedUri) {
        if (playbackExpectedTrackUri == null || playbackExpectedTrackUri.isEmpty()
                || reportedUri == null || reportedUri.trim().isEmpty()) return false;
        if (playbackExpectedTrackUri.equals(reportedUri)) return true;
        try {
            java.net.URI expected = new java.net.URI(playbackExpectedTrackUri).normalize();
            java.net.URI actual = new java.net.URI(reportedUri).normalize();
            return equalsIgnoreCase(expected.getScheme(), actual.getScheme())
                    && equalsIgnoreCase(expected.getHost(), actual.getHost())
                    && effectivePort(expected) == effectivePort(actual)
                    && safeString(expected.getRawPath()).equals(safeString(actual.getRawPath()))
                    && safeString(expected.getRawQuery()).equals(safeString(actual.getRawQuery()));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int effectivePort(java.net.URI uri) {
        if (uri == null) return -1;
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private boolean equalsIgnoreCase(String left, String right) {
        return left == null ? right == null : right != null && left.equalsIgnoreCase(right);
    }

    private String safeString(String value) { return value == null ? "" : value.trim(); }

    private String safeTrackLabel(String value) {
        if (value == null || value.trim().isEmpty()) return "<empty>";
        try {
            java.net.URI uri = new java.net.URI(value);
            return String.valueOf(uri.getScheme()) + "://" + String.valueOf(uri.getHost())
                    + safeString(uri.getRawPath());
        } catch (Throwable ignored) {
            return value.length() > 100 ? value.substring(0, 100) : value;
        }
    }

    /** Transport-state fallback used when position data is missing, stale, or rejected. */
    private void pollTransportStatus(final ControlPoint control, final RemoteService service,
                                     final int generation) {
        if (generation != playbackMonitorGeneration || playbackEndReported) return;
        control.execute(new GetTransportInfo(service) {
            @Override public void received(ActionInvocation invocation, TransportInfo info) {
                if (generation != playbackMonitorGeneration || playbackEndReported) return;
                String state = info == null ? "" : String.valueOf(info.getCurrentTransportState());
                if (!handleTransportState(generation, state)) {
                    scheduleNextPositionPoll(generation);
                }
            }
            @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                if (generation == playbackMonitorGeneration) scheduleNextPositionPoll(generation);
            }
        });
    }

    private void reportPlaybackEnded(final int generation, long elapsed, long duration, String reason) {
        if (generation != playbackMonitorGeneration || playbackEndReported) return;
        playbackEndReported = true;
        LOG.i("dlna-cast reached end: elapsed=" + elapsed + " duration=" + duration + " reason=" + reason
                + " startConfirmed=" + playbackStartPositionConfirmed
                + " sawProgress=" + playbackSawProgress
                + " expectedStart=" + playbackExpectedInitialElapsedSeconds
                + " track=" + safeTrackLabel(playbackExpectedTrackUri));
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (generation != playbackMonitorGeneration) return;
                PlaybackEndListener current = playbackEndListener;
                if (current != null) current.onPlaybackEnded();
            }
        });
    }

    private void reportPlaybackError(final int generation, final String state) {
        if (generation != playbackMonitorGeneration || playbackEndReported) return;
        playbackEndReported = true;
        LOG.i("dlna-cast renderer reported playback error state=" + state
                + " track=" + safeTrackLabel(playbackExpectedTrackUri));
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (generation != playbackMonitorGeneration) return;
                PlaybackEndListener current = playbackEndListener;
                if (current != null) current.onPlaybackError(state);
            }
        });
    }

    private void scheduleNextPositionPoll(int generation) {
        if (generation == playbackMonitorGeneration && playbackMonitor != null
                && monitoredDevice != null && !playbackEndReported) {
            mainHandler.removeCallbacks(playbackMonitor);
            mainHandler.postDelayed(playbackMonitor, 2500L);
        }
    }

    public void stop(final CastDevice device, final CastCallback callback) {
        ControlPoint control = upnpService == null ? null : upnpService.getControlPoint();
        RemoteService service = findAVTransport(device);
        if (control == null || service == null) { postFail(callback, "设备离线"); return; }
        control.execute(new Stop(service) {
            @Override public void success(ActionInvocation invocation) { postSuccess(callback); }
            @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                postFail(callback, defaultMsg);
            }
        });
    }

    public void pause(final CastDevice device, final CastCallback callback) {
        ControlPoint control = upnpService == null ? null : upnpService.getControlPoint();
        RemoteService service = findAVTransport(device);
        if (control == null || service == null) { postFail(callback, "设备离线"); return; }
        control.execute(new Pause(service) {
            @Override public void success(ActionInvocation invocation) { postSuccess(callback); }
            @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                postFail(callback, defaultMsg);
            }
        });
    }

    public void resume(final CastDevice device, final CastCallback callback) {
        ControlPoint control = upnpService == null ? null : upnpService.getControlPoint();
        RemoteService service = findAVTransport(device);
        if (control == null || service == null) { postFail(callback, "设备离线"); return; }
        control.execute(new Play(service) {
            @Override public void success(ActionInvocation invocation) { postSuccess(callback); }
            @Override public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                postFail(callback, defaultMsg);
            }
        });
    }

    public interface PlaybackEndListener {
        void onPlaybackEnded();
        void onPlaybackError(String state);
    }

    public void cast(final CastDevice device, final CastVideo video, final CastCallback callback) {
        ControlPoint control = upnpService == null ? null : upnpService.getControlPoint();
        RemoteService service = findAVTransport(device);
        if (control == null || service == null) {
            LOG.e("dlna-cast abort: device=" + (device == null ? "null" : device.getName())
                    + " upnpReady=" + (upnpService != null)
                    + " controlReady=" + (control != null)
                    + " avTransportFound=" + (service != null));
            postFail(callback, control == null ? "DLNA 控制服务尚未就绪" : "设备未提供 AVTransport 服务");
            return;
        }
        LOG.i("dlna-cast start device=" + device.getName() + ", id=" + device.getId()
                + ", url=" + video.getUrl() + ", mime=" + CastMediaProxy.mimeTypeForUrl(video.getUrl()));
        control.execute(uriAction(control, service, video, callback));
    }

    private RemoteService findAVTransport(CastDevice device) {
        if (upnpService == null || device == null) return null;
        for (org.fourthline.cling.model.meta.Device item : upnpService.getRegistry().getDevices(RENDERER_TYPE)) {
            if (!(item instanceof RemoteDevice)) continue;
            RemoteDevice remote = (RemoteDevice) item;
            if (remote.getIdentity().getUdn().getIdentifierString().equals(device.getId())) {
                return remote.findService(AVT_TYPE);
            }
        }
        return null;
    }

    private SetAVTransportURI uriAction(final ControlPoint control, final RemoteService service, final CastVideo video, final CastCallback callback) {
        String metaData = buildMetaData(video);
        return new SetAVTransportURI(service, video.getUrl(), metaData) {
            @Override
            public void success(ActionInvocation invocation) {
                LOG.i("dlna-cast SetAVTransportURI accepted url=" + video.getUrl()
                        + " mime=" + CastMediaProxy.mimeTypeForUrl(video.getUrl()));
                control.execute(playAction(control, service, video, callback));
            }

            @Override
            public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                LOG.e("dlna-cast SetAVTransportURI failure: " + formatResponse(operation, defaultMsg));
                postFail(callback, defaultMsg);
            }
        };
    }

    private Play playAction(final ControlPoint control, final RemoteService service, final CastVideo video, final CastCallback callback) {
        return new Play(service) {
            @Override
            public void success(ActionInvocation invocation) {
                LOG.i("dlna-cast Play accepted title=" + video.getName() + " url=" + video.getUrl());
                if (video.getPosition() > 0) control.execute(seekAction(service, video.getPosition()));
                postSuccess(callback);
            }

            @Override
            public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                LOG.e("dlna-cast Play failure: " + formatResponse(operation, defaultMsg));
                postFail(callback, defaultMsg);
            }
        };
    }

    private Seek seekAction(RemoteService service, long position) {
        return new Seek(service, SeekMode.REL_TIME, formatMs(position)) {
            @Override
            public void success(ActionInvocation invocation) {
            }

            @Override
            public void failure(ActionInvocation invocation, UpnpResponse operation, String defaultMsg) {
                LOG.i("dlna-cast Seek ignored: " + formatResponse(operation, defaultMsg));
            }
        };
    }

    private String buildMetaData(CastVideo video) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" ");
            sb.append("xmlns:dc=\"http://purl.org/dc/elements/1.1/\" ");
            sb.append("xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">");
            sb.append("<item id=\"0\" parentID=\"-1\" restricted=\"0\">");
            sb.append("<dc:title>").append(escapeXml(video.getName())).append("</dc:title>");
            sb.append("<dc:creator></dc:creator>");
            sb.append("<upnp:class>object.item.videoItem</upnp:class>");
            String mimeType = CastMediaProxy.mimeTypeForUrl(video.getUrl());
            // UPnP renderers use protocolInfo to select a decoder. Advertising every stream as
            // video/* causes many TV receivers to reject HLS playlists before requesting them.
            sb.append("<res protocolInfo=\"http-get:*:").append(escapeXml(mimeType))
                    .append(":*\">").append(escapeXml(video.getUrl())).append("</res>");
            sb.append("</item>");
            sb.append("</DIDL-Lite>");
            return sb.toString();
        } catch (Exception e) {
            LOG.e("dlna-cast metadata failure: " + e.getMessage());
            return "";
        }
    }

    private String escapeXml(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("'", "&apos;")
                .replace("\"", "&quot;");
    }

    private String formatMs(long ms) {
        if (ms <= 0) return "00:00:00";
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    private String formatResponse(UpnpResponse operation, String defaultMsg) {
        if (operation == null) return defaultMsg == null ? "" : defaultMsg;
        return operation.getStatusCode() + " " + operation.getStatusMessage() + " " + (defaultMsg == null ? "" : defaultMsg);
    }

    private void postSuccess(final CastCallback callback) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (callback != null) callback.onResult(true, "");
            }
        });
    }

    private void postFail(final CastCallback callback, final String msg) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (callback != null) callback.onResult(false, msg == null ? "投屏失败" : msg);
            }
        });
    }

    public interface DeviceListener {
        void onDeviceChanged();
    }

    public interface CastCallback {
        void onResult(boolean success, String msg);
    }
}

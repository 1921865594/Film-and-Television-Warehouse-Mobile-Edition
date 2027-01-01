package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.dlna.CastDevice;
import com.github.tvbox.osc.dlna.CastVideo;
import com.github.tvbox.osc.dlna.CastQueueItem;
import com.github.tvbox.osc.dlna.CastSource;
import com.github.tvbox.osc.dlna.CastSessionService;
import com.github.tvbox.osc.dlna.CastSourceResolver;
import com.github.tvbox.osc.dlna.CastMediaProxy;
import com.github.tvbox.osc.dlna.DLNACastManager;
import com.github.tvbox.osc.player.thirdparty.RemoteTVBox;
import com.owen.tvrecyclerview.widget.TvRecyclerView;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

import okhttp3.Call;
import okhttp3.Response;

import com.github.tvbox.osc.util.GlassTip;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import androidx.appcompat.widget.SwitchCompat;
public class CastDeviceDialog extends BaseDialog {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, CastDevice> devices = new LinkedHashMap<>();
    private final CastVideo video;
    private final DeviceAdapter adapter = new DeviceAdapter();
    private OnCastListener onCastListener;
    private TextView title;
    private ProgressBar progressBar;
    private TextView tvScanning;
    private TextView tvEmpty;
    private TextView tvCastStatus;
    private ProgressBar castProgress;
    private TextView btnRefresh;
    private boolean searchFinished;
    private final List<CastQueueItem> castQueue;
    private final int currentQueueIndex;
    private CastDevice selectedDevice;
    private boolean castSessionStarted;
    private int successfulSourceIndex;
    private String successfulResolvedUrl = "";
    private int castAttemptGeneration;
    private boolean castInProgress;
    private String lastCastError = "";
    private final Set<String> pendingProxyUrls = new HashSet<>();
    private Runnable castTimeout;
    private long castAttemptStartedAt;
    private SwitchCompat switchAutoPlay;

    public CastDeviceDialog(@NonNull @NotNull Context context, CastVideo video) {
        this(context, video, null, 0);
    }

    public CastDeviceDialog(@NonNull @NotNull Context context, CastVideo video,
                            List<CastQueueItem> castQueue, int currentQueueIndex) {
        super(context);
        this.video = video;
        this.castQueue = castQueue == null ? new ArrayList<CastQueueItem>() : new ArrayList<>(castQueue);
        this.currentQueueIndex = currentQueueIndex;
        setContentView(R.layout.dialog_cast);
        applyDialogInsetsToView(findViewById(R.id.dialogContent), false);
        setCanceledOnTouchOutside(true);
        // 窗口铺满全屏：蒙层才能盖住整个页面（floating 窗口默认按内容收缩，会左右露空隙）
        Window window = getWindow();
        if (window != null) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.MATCH_PARENT;
            window.setAttributes(lp);
        }
        applyResponsiveSize();
    }

    /** 按屏幕宽度 / 高度调整卡片与设备列表尺寸，横竖屏都不至于又窄又长 */
    private void applyResponsiveSize() {
        try {
            DisplayMetrics dm = getContext().getResources().getDisplayMetrics();
            View card = findViewById(R.id.castCard);
            if (card != null) {
                int width = Math.min(dm.widthPixels - dp(32), dp(340));
                if (width < dp(220)) width = Math.max(dp(200), dm.widthPixels - dp(16));
                ViewGroup.LayoutParams lp = card.getLayoutParams();
                if (lp != null) {
                    lp.width = width;
                    card.setLayoutParams(lp);
                }
            }
            View listBox = findViewById(R.id.castListContainer);
            if (listBox != null) {
                // 列表高度随屏幕高度收缩，给标题 / 提示 / 按钮留出空间
                int height = Math.min(dp(220), Math.max(dp(120), dm.heightPixels - dp(260)));
                ViewGroup.LayoutParams lp = listBox.getLayoutParams();
                if (lp != null) {
                    lp.height = height;
                    listBox.setLayoutParams(lp);
                }
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    private int dp(int value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        title = findViewById(R.id.title);
        switchAutoPlay = findViewById(R.id.switchAutoPlay);
        if (switchAutoPlay != null) {
            switchAutoPlay.setChecked(Hawk.get(HawkConfig.CAST_AUTO_PLAY, false));
            switchAutoPlay.setOnCheckedChangeListener((buttonView, checked) ->
                    Hawk.put(HawkConfig.CAST_AUTO_PLAY, checked));
        }
        progressBar = findViewById(R.id.progressBar);
        tvScanning = findViewById(R.id.tvScanning);
        tvEmpty = findViewById(R.id.tvEmpty);
        tvCastStatus = findViewById(R.id.tvCastStatus);
        castProgress = findViewById(R.id.castProgress);
        btnRefresh = findViewById(R.id.btnRefresh);
        TextView btnCancel = findViewById(R.id.btnCancel);
        TvRecyclerView list = findViewById(R.id.list);
        list.setAdapter(adapter);
        title.setText("投屏到设备");
        setCastStatus("请选择电视设备开始投屏", false);
        // 蒙层点击 = 关闭
        View scrim = findViewById(R.id.scrim);
        if (scrim != null) {
            scrim.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismiss();
                }
            });
        }
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshDevices();
            }
        });
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
            }
        });
        searchDevices();
    }

    @Override
    public void dismiss() {
        // Invalidate outstanding resolver/probe callbacks before releasing temporary proxy URLs.
        castAttemptGeneration++;
        if (castTimeout != null) handler.removeCallbacks(castTimeout);
        castTimeout = null;
        handler.removeCallbacksAndMessages(null);
        DLNACastManager.get().setDeviceListener(null);
        if (!castSessionStarted) {
            for (String proxyUrl : new ArrayList<>(pendingProxyUrls)) {
                CastMediaProxy.unregisterTarget(proxyUrl);
            }
            pendingProxyUrls.clear();
            DLNACastManager.get().release(getContext());
        }
        super.dismiss();
    }

    public void setOnCastListener(OnCastListener listener) {
        this.onCastListener = listener;
    }

    private void searchDevices() {
        searchFinished = false;
        updateState();
        searchTvBoxDevices();
        searchDlnaDevices();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                searchFinished = true;
                updateState();
            }
        }, 15000);
    }

    private void refreshDevices() {
        if (castInProgress) {
            GlassTip.show(getContext(), "正在连接设备，请稍候");
            return;
        }
        handler.removeCallbacksAndMessages(null);
        DLNACastManager.get().setDeviceListener(null);
        DLNACastManager.get().release(getContext());
        devices.clear();
        adapter.setData(new ArrayList<CastDevice>());
        searchDevices();
    }

    private void searchTvBoxDevices() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                RemoteTVBox tv = new RemoteTVBox();
                RemoteTVBox.searchAvalible(tv.new Callback() {
                    @Override
                    public void found(final String viewHost, boolean end) {
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                addDevice(CastDevice.tvbox(viewHost));
                            }
                        });
                    }

                    @Override
                    public void fail(boolean all, boolean end) {
                        if (end) {
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    updateTitle();
                                }
                            });
                        }
                    }
                });
            }
        }).start();
    }

    private void searchDlnaDevices() {
        DLNACastManager.get().setDeviceListener(new DLNACastManager.DeviceListener() {
            @Override
            public void onDeviceChanged() {
                for (CastDevice device : DLNACastManager.get().getDevices()) {
                    addDevice(device);
                }
            }
        });
        DLNACastManager.get().init(getContext());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                DLNACastManager.get().search();
            }
        }, 1000);
    }

    private void addDevice(CastDevice device) {
        devices.put(device.getType() + ":" + device.getId(), device);
        adapter.setData(new ArrayList<>(devices.values()));
        updateState();
    }

    private void updateTitle() {
        updateState();
    }

    private void updateState() {
        if (title == null) return;
        title.setText("投屏到设备");
        boolean hasDevice = !devices.isEmpty();
        if (progressBar != null) progressBar.setVisibility(!hasDevice && !searchFinished ? View.VISIBLE : View.GONE);
        if (tvScanning != null) tvScanning.setVisibility(!hasDevice && !searchFinished ? View.VISIBLE : View.GONE);
        if (tvEmpty != null) tvEmpty.setVisibility(!hasDevice && searchFinished ? View.VISIBLE : View.GONE);
        if (btnRefresh != null) btnRefresh.setEnabled(!castInProgress);
        if (switchAutoPlay != null) switchAutoPlay.setEnabled(!castInProgress);
        adapter.notifyDataSetChanged();
    }

    private void setCastStatus(String message, boolean working) {
        castInProgress = working;
        if (tvCastStatus != null) {
            tvCastStatus.setText(message == null ? "" : message);
            tvCastStatus.setAlpha(working ? 1.0f : 0.88f);
        }
        if (castProgress != null) castProgress.setVisibility(working ? View.VISIBLE : View.GONE);
        if (btnRefresh != null) btnRefresh.setEnabled(!working);
        if (switchAutoPlay != null) switchAutoPlay.setEnabled(!working);
        adapter.notifyDataSetChanged();
    }

    private void castToDevice(final CastDevice device) {
        if (device == null) return;
        if (castInProgress) {
            GlassTip.show(getContext(), "正在连接" + (selectedDevice == null ? "设备" : selectedDevice.getName()) + "，请稍候");
            return;
        }
        selectedDevice = device;
        lastCastError = "";
        final int generation = ++castAttemptGeneration;
        castAttemptStartedAt = android.os.SystemClock.elapsedRealtime();
        final List<CastSource> candidates = getCurrentEpisodeCastSources();
        LOG_CAST("用户选择设备=" + device.getName() + " type=" + device.getType()
                + " candidates=" + candidates.size()
                + (candidates.isEmpty() ? "" : " firstResolved=" + candidates.get(0).isResolved()
                + " firstNeedsResolution=" + candidates.get(0).needsResolution()
                + " firstHeaders=" + candidates.get(0).getHeaders().keySet()));
        setCastStatus("正在连接 " + device.getName() + "，准备播放地址…", true);
        if (castTimeout != null) handler.removeCallbacks(castTimeout);
        castTimeout = new Runnable() {
            @Override public void run() {
                if (generation == castAttemptGeneration && castInProgress && isShowing()) {
                    LOG_CAST("投屏连接总超时 device=" + device.getName());
                    handleCastResult(false, "连接超时：设备或线路没有响应，请刷新设备后重试");
                }
            }
        };
        // The active URL uses the fast path; fallback URLs have short bounded probes.
        handler.postDelayed(castTimeout, 20000L);
        if (candidates.isEmpty()) {
            lastCastError = "没有可用的当前集投屏线路";
            handleCastResult(false, lastCastError);
            return;
        }
        tryCastSource(device, candidates, 0, generation);
    }

    /** Current player URL is first, followed by the remaining source candidates in UI order. */
    private List<CastSource> getCurrentEpisodeCastSources() {
        ArrayList<CastSource> candidates = new ArrayList<>();
        ArrayList<CastSource> original = new ArrayList<>();
        String title = video == null ? "视频" : video.getName();
        if (currentQueueIndex >= 0 && currentQueueIndex < castQueue.size()) {
            CastQueueItem item = castQueue.get(currentQueueIndex);
            title = item.getTitle();
            original.addAll(item.getSources());
        }

        if (video != null && !TextUtils.isEmpty(video.getUrl())) {
            String activeUrl = video.getUrl().trim();
            CastSource matching = null;
            for (CastSource source : original) {
                if (source != null && activeUrl.equals(source.getUrl().trim())) {
                    matching = source;
                    break;
                }
            }
            HashMap<String, String> activeHeaders = mergeHeaders(
                    matching == null ? null : matching.getHeaders(), video.getHeaders());
            candidates.add(new CastSource(activeUrl, activeHeaders,
                    matching == null ? "当前正在播放（已解析）" : matching.getSourceName(),
                    matching == null ? "" : matching.getSourceKey(),
                    matching == null ? "" : matching.getPlayFlag(), true));
        }

        Set<String> seen = new HashSet<>();
        for (CastSource source : candidates) seen.add(source.getUrl().trim());
        for (CastSource source : original) {
            if (source == null || TextUtils.isEmpty(source.getUrl())) continue;
            String key = source.getUrl().trim();
            if (seen.add(key)) candidates.add(source);
        }

        // Keep the service's queue and the dialog's candidate indices aligned. This also
        // preserves the active sourceKey/playFlag so next-episode preload prefers that line.
        if (currentQueueIndex >= 0 && currentQueueIndex < castQueue.size() && !candidates.isEmpty()) {
            castQueue.set(currentQueueIndex, new CastQueueItem(title, candidates));
        }
        return candidates;
    }

    private void tryCastSource(final CastDevice device, final List<CastSource> candidates,
                               final int candidateIndex, final int generation) {
        if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                || selectedDevice == null || !selectedDevice.equals(device)) return;
        if (candidateIndex >= candidates.size()) {
            String message = TextUtils.isEmpty(lastCastError)
                    ? "当前集所有投屏线路均不可用" : "所有线路均失败：" + lastCastError;
            handleCastResult(false, message);
            return;
        }
        final CastSource candidate = candidates.get(candidateIndex);
        final String label = TextUtils.isEmpty(candidate.getSourceName())
                ? "线路 " + (candidateIndex + 1) : candidate.getSourceName();
        setCastStatus("正在准备线路 " + (candidateIndex + 1) + "/" + candidates.size()
                + "：" + label, true);

        // Fastest path: this is the exact URL which the in-app player is already playing.
        // It has already passed the app's resolver/player startup, so running another manifest
        // + segment preflight would only duplicate network I/O and delay the first cast.
        if (candidateIndex == 0 && !candidate.needsResolution() && video != null
                && !TextUtils.isEmpty(video.getUrl())
                && video.getUrl().trim().equals(candidate.getUrl().trim())) {
            HashMap<String, String> activeHeaders = mergeHeaders(candidate.getHeaders(), video.getHeaders());
            LOG_CAST("fast-start use active player URL directly; skip resolver and duplicate preflight; headers="
                    + activeHeaders.keySet());
            handleResolvedCandidate(device, candidates, candidateIndex, generation,
                    candidate, label, candidate.getUrl(), activeHeaders);
            return;
        }

        CastSourceResolver.resolve(candidate, new CastSourceResolver.Callback() {
            @Override public void onResolved(String resolvedUrl, HashMap<String, String> resolvedHeaders,
                                             String error) {
                if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                        || selectedDevice == null || !selectedDevice.equals(device)) return;
                if (TextUtils.isEmpty(resolvedUrl)) {
                    lastCastError = label + "解析失败：" + (TextUtils.isEmpty(error) ? "没有返回媒体地址" : error);
                    LOG_CAST(lastCastError);
                    tryCastSource(device, candidates, candidateIndex + 1, generation);
                    return;
                }
                HashMap<String, String> headers = mergeHeaders(resolvedHeaders,
                        video == null ? null : video.getHeaders());
                handleResolvedCandidate(device, candidates, candidateIndex, generation,
                        candidate, label, resolvedUrl, headers);
            }
        });
    }

    private void handleResolvedCandidate(final CastDevice device, final List<CastSource> candidates,
                                         final int candidateIndex, final int generation,
                                         final CastSource candidate, final String label,
                                         final String resolvedUrl, final HashMap<String, String> headers) {
        if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                || selectedDevice == null || !selectedDevice.equals(device)) return;
        final String rendererUrl = device.getType() == CastDevice.TYPE_DLNA
                ? CastMediaProxy.registerTarget(getContext(), resolvedUrl, headers, device)
                : CastSourceResolver.makeRendererReachableUrl(getContext(), resolvedUrl, device);
        if (TextUtils.isEmpty(rendererUrl)) {
            lastCastError = label + "地址不可被电视访问";
            LOG_CAST(lastCastError);
            tryCastSource(device, candidates, candidateIndex + 1, generation);
            return;
        }

        if (device.getType() == CastDevice.TYPE_DLNA) {
            pendingProxyUrls.add(rendererUrl);
            boolean trustedActiveUrl = candidateIndex == 0 && !candidate.needsResolution()
                    && video != null && !TextUtils.isEmpty(video.getUrl())
                    && resolvedUrl.equals(video.getUrl().trim());
            if (trustedActiveUrl) {
                long elapsed = android.os.SystemClock.elapsedRealtime() - castAttemptStartedAt;
                LOG_CAST("秒播路径：复用正在播放的媒体地址，跳过重复预检；elapsedMs="
                        + elapsed + " headers=" + headers.keySet());
                sendDlnaCast(device, rendererUrl, headers, label, candidates, candidateIndex, generation);
            } else {
                setCastStatus("正在快速检查备用线路：" + label, true);
                CastSourceResolver.probeResolvedUrl(rendererUrl, headers,
                        new CastSourceResolver.ProbeCallback() {
                    @Override public void onProbed(boolean accessible, String detail) {
                        if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                                || selectedDevice == null || !selectedDevice.equals(device)) {
                            CastMediaProxy.unregisterTarget(rendererUrl);
                            pendingProxyUrls.remove(rendererUrl);
                            return;
                        }
                        if (!accessible) {
                            lastCastError = label + "快速预检失败：" + detail;
                            LOG_CAST(lastCastError);
                            CastMediaProxy.unregisterTarget(rendererUrl);
                            pendingProxyUrls.remove(rendererUrl);
                            tryCastSource(device, candidates, candidateIndex + 1, generation);
                            return;
                        }
                        sendDlnaCast(device, rendererUrl, headers, label, candidates, candidateIndex, generation);
                    }
                });
            }
        } else {
            setCastStatus("正在向 TVBox " + device.getName() + " 发送播放请求…", true);
            try {
                String url = buildTvBoxUrl(rendererUrl, headers);
                Map<String, String> params = new HashMap<>();
                params.put("do", "push");
                params.put("url", url);
                RemoteTVBox.post("http://" + device.getId() + "/action", params,
                        new okhttp3.Callback() {
                    @Override public void onFailure(Call call, IOException e) {
                        handler.post(new Runnable() {
                            @Override public void run() {
                                if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                                        || selectedDevice == null || !selectedDevice.equals(device)) return;
                                lastCastError = label + "推送失败：" + e.getMessage();
                                LOG_CAST(lastCastError);
                                tryCastSource(device, candidates, candidateIndex + 1, generation);
                            }
                        });
                    }
                    @Override public void onResponse(Call call, Response response) throws IOException {
                        final int code = response.code();
                        final String body;
                        try {
                            body = response.body() == null ? "" : response.body().string().trim();
                        } finally { response.close(); }
                        handler.post(new Runnable() {
                            @Override public void run() {
                                if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                                        || selectedDevice == null || !selectedDevice.equals(device)) return;
                                if (code >= 200 && code < 300 && "ok".equalsIgnoreCase(body)) {
                                    successfulSourceIndex = candidateIndex;
                                    successfulResolvedUrl = rendererUrl;
                                    handleCastResult(true, "");
                                } else {
                                    lastCastError = label + "推送响应异常：HTTP " + code
                                            + (TextUtils.isEmpty(body) ? "" : " / " + body);
                                    LOG_CAST(lastCastError);
                                    tryCastSource(device, candidates, candidateIndex + 1, generation);
                                }
                            }
                        });
                    }
                });
            } catch (Exception error) {
                lastCastError = label + "推送异常：" + error.getMessage();
                LOG_CAST(lastCastError);
                tryCastSource(device, candidates, candidateIndex + 1, generation);
            }
        }
    }

    private void sendDlnaCast(final CastDevice device, final String rendererUrl,
                              final HashMap<String, String> headers, final String label,
                              final List<CastSource> candidates, final int candidateIndex,
                              final int generation) {
        if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                || selectedDevice == null || !selectedDevice.equals(device)) return;
        setCastStatus("正在向电视 " + device.getName() + " 发送播放命令…", true);
        String title = video == null ? "视频" : video.getName();
        DLNACastManager.get().cast(device,
                new CastVideo(rendererUrl, title, headers,
                        video == null ? 0 : video.getPosition()),
                new DLNACastManager.CastCallback() {
            @Override public void onResult(boolean success, String msg) {
                if (generation != castAttemptGeneration || !isShowing() || !castInProgress
                        || selectedDevice == null || !selectedDevice.equals(device)) {
                    if (!success) {
                        CastMediaProxy.unregisterTarget(rendererUrl);
                        pendingProxyUrls.remove(rendererUrl);
                    }
                    return;
                }
                if (success) {
                    successfulSourceIndex = candidateIndex;
                    successfulResolvedUrl = rendererUrl;
                    pendingProxyUrls.remove(rendererUrl); // session service now owns it
                    long elapsed = android.os.SystemClock.elapsedRealtime() - castAttemptStartedAt;
                    LOG_CAST("DLNA SetURI/Play accepted elapsedMs=" + elapsed + " source=" + label);
                    handleCastResult(true, "");
                } else {
                    lastCastError = label + "电视拒绝播放：" + msg;
                    LOG_CAST(lastCastError);
                    CastMediaProxy.unregisterTarget(rendererUrl);
                    pendingProxyUrls.remove(rendererUrl);
                    tryCastSource(device, candidates, candidateIndex + 1, generation);
                }
            }
        });
    }

    private HashMap<String, String> mergeHeaders(Map<String, String> primary, Map<String, String> fallback) {
        HashMap<String, String> merged = new HashMap<>();
        if (fallback != null) merged.putAll(fallback);
        if (primary != null) {
            for (Map.Entry<String, String> entry : primary.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                String existing = null;
                for (String key : merged.keySet()) {
                    if (key.equalsIgnoreCase(entry.getKey())) { existing = key; break; }
                }
                if (existing != null) merged.remove(existing);
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        return merged;
    }

    private void LOG_CAST(String message) {
        com.github.tvbox.osc.util.LOG.i("cast-initial-source: " + message);
    }

    private String buildTvBoxUrl(String url, HashMap<String, String> headers) throws Exception {
        if (headers == null || headers.isEmpty()) return url;
        String json = new org.json.JSONObject(headers).toString();
        return url + "@Headers=" + URLEncoder.encode(json, "UTF-8") + "@";
    }

    private void handleCastResult(boolean success, String msg) {
        if (castTimeout != null) handler.removeCallbacks(castTimeout);
        castTimeout = null;
        if (success) {
            castInProgress = false;
            setCastStatus("已成功向 " + (selectedDevice == null ? "设备" : selectedDevice.getName()) + " 发送投屏", false);
            GlassTip.show(getContext(), "投屏成功");
            if (onCastListener != null) onCastListener.onCastSuccess();
            if (selectedDevice != null) {
                ArrayList<CastQueueItem> queue = new ArrayList<>(castQueue);
                if (queue.isEmpty()) {
                    ArrayList<CastSource> sources = new ArrayList<>();
                    sources.add(new CastSource(video.getUrl(), video.getHeaders(), "当前线路"));
                    queue.add(new CastQueueItem(video.getName(), sources));
                }
                boolean autoPlay = switchAutoPlay != null && switchAutoPlay.isChecked();
                CastSessionService.startSession(getContext(), selectedDevice, queue,
                        Math.max(0, Math.min(currentQueueIndex, queue.size() - 1)),
                        successfulSourceIndex, autoPlay, successfulResolvedUrl,
                        video == null ? 0L : video.getPosition());
                CastSessionService.requestBatteryOptimizationExemption(getContext());
                castSessionStarted = true;
            }
            dismiss();
        } else {
            castAttemptGeneration++; // discard any late resolver/probe callbacks from this attempt
            castInProgress = false;
            for (String proxyUrl : new ArrayList<>(pendingProxyUrls)) {
                CastMediaProxy.unregisterTarget(proxyUrl);
            }
            pendingProxyUrls.clear();
            String visibleMessage = TextUtils.isEmpty(msg) ? "投屏失败，请检查设备和线路" : msg;
            setCastStatus(visibleMessage, false);
            LOG_CAST("最终失败：" + visibleMessage);
            GlassTip.show(getContext(), visibleMessage.length() > 48
                    ? visibleMessage.substring(0, 48) + "…" : visibleMessage);
            if (onCastListener != null) onCastListener.onCastFailed();
        }
    }

    public interface OnCastListener {
        void onCastSuccess();

        void onCastFailed();
    }

    private class DeviceAdapter extends RecyclerView.Adapter<DeviceAdapter.DeviceHolder> {
        private final List<CastDevice> data = new ArrayList<>();

        void setData(List<CastDevice> devices) {
            data.clear();
            data.addAll(devices);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public DeviceHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new DeviceHolder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_cast_device, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull DeviceHolder holder, final int position) {
            final CastDevice device = data.get(position);
            TextView name = holder.itemView.findViewById(R.id.tvDeviceName);
            TextView ip = holder.itemView.findViewById(R.id.tvDeviceIp);
            boolean isSelected = selectedDevice != null && selectedDevice.equals(device);
            name.setText(device.getName() + (castInProgress && isSelected ? "  · 正在连接" : ""));
            ip.setText((device.getType() == CastDevice.TYPE_DLNA ? "DLNA  " : "TVBox  ") + device.getId());
            holder.itemView.setAlpha(castInProgress && !isSelected ? 0.48f : 1.0f);
            holder.itemView.setEnabled(true);
            holder.itemView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    castToDevice(device);
                }
            });
        }

        @Override
        public int getItemCount() {
            return data.size();
        }

        class DeviceHolder extends RecyclerView.ViewHolder {
            DeviceHolder(@NonNull View itemView) {
                super(itemView);
            }
        }
    }
}

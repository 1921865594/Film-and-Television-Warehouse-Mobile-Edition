package com.github.tvbox.osc.ui.activity;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.graphics.PixelFormat;
import android.view.SurfaceHolder;
import android.view.View;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.util.MBoxLogManager;
import com.github.tvbox.osc.ui.widget.AspectRatioSurfaceView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 兼容 Android 9/10 电视盒子的二维码扫描。
 * 使用 Camera1 将连续预览输出到 SurfaceView，并通过 PreviewCallback 读取每一帧。
 * 使用普通 SurfaceView 层级（ZOrderOnTop=false），避免相机预览覆盖其它界面控件。
 */
@SuppressWarnings("deprecation")
public class ScanActivity extends BaseActivity implements SurfaceHolder.Callback, Camera.PreviewCallback {
    private static final int REQUEST_CAMERA_PERMISSION = 30982;
    private static final long PREVIEW_WATCHDOG_INTERVAL_MS = 3000L;

    private AspectRatioSurfaceView preview;
    private SurfaceHolder previewHolder;
    private TextView tvHint;
    private Camera camera;

    private volatile boolean surfaceReady;
    private volatile boolean activityResumed;
    private volatile boolean cameraPermissionGranted;
    private volatile boolean resultShown;
    private boolean permissionRequestInFlight;
    private boolean permissionRequestedThisInstance;
    private boolean cameraStarting;
    private int previewWidth;
    private int previewHeight;
    private int cameraGeneration;
    private int watchdogRestartCount;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService decodeExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private final AtomicLong previewFrameCount = new AtomicLong(0L);
    private final MultiFormatReader reader = new MultiFormatReader();

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_qr_scan_camera1;
    }

    @Override
    protected boolean shouldRefreshAutoSize() {
        return true;
    }

    @Override
    protected void init() {
        preview = findViewById(R.id.scanPreview);
        // Keep the camera Surface inside the normal Activity window composition. A SurfaceView
        // placed on top of the whole window can cover siblings and make its preview area appear
        // black on some Android 14/15/16 vendor builds.
        preview.setZOrderOnTop(false);
        preview.setZOrderMediaOverlay(false);
        previewHolder = preview.getHolder();
        previewHolder.setFormat(PixelFormat.OPAQUE);
        previewHolder.addCallback(this);
        surfaceReady = previewHolder.getSurface() != null && previewHolder.getSurface().isValid();
        MBoxLogManager.record("SCAN_UI", "扫码预览使用 Camera1 + 原生 SurfaceView；ZOrderOnTop=false，使用普通 Activity 窗口合成层级");
        tvHint = findViewById(R.id.tvScanHint);

        // 预览卡片按实际可用高度布局；相机直接输出到卡片中的 Surface，不叠加覆盖视图。
        View scanRegion = findViewById(R.id.scanPreviewRegion);
        if (scanRegion != null) {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int screenHeightDp = Math.round(dm.heightPixels / dm.density);
            boolean landscape = dm.widthPixels > dm.heightPixels;
            boolean compact = screenHeightDp < 420;
            int reservedDp = landscape ? (compact ? 112 : 162) : (compact ? 138 : 190);
            int usableDp = Math.max(96, screenHeightDp - reservedDp);
            float fillRatio = landscape ? (compact ? 0.70f : 0.68f) : (compact ? 0.62f : 0.66f);
            int cardHeightDp = Math.min(landscape ? 440 : 520,
                    Math.max(Math.min(compact ? 120 : 220, usableDp), Math.round(usableDp * fillRatio)));
            cardHeightDp = Math.min(cardHeightDp, usableDp);
            LinearLayout.LayoutParams regionLp = (LinearLayout.LayoutParams) scanRegion.getLayoutParams();
            regionLp.height = Math.round(cardHeightDp * dm.density);
            regionLp.weight = 0f;
            scanRegion.setLayoutParams(regionLp);
            if (compact) {
                View subtitle = findViewById(R.id.tvScanSubtitle);
                if (subtitle != null) subtitle.setVisibility(View.GONE);
                View footerDetail = findViewById(R.id.tvScanFooterDetail);
                if (footerDetail != null) footerDetail.setVisibility(View.GONE);
            }
            MBoxLogManager.record("SCAN_UI", "SurfaceView 预览卡片高度=" + cardHeightDp
                    + "dp，屏幕可用高度=" + usableDp + "dp，compact=" + compact
                    + "，无独立遮罩层");
        }
        findViewById(R.id.btnScanBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        reader.setHints(hints);
        MBoxLogManager.record("SCAN", "扫码页面初始化；使用 Camera1 + SurfaceView 实时预览");
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        ensureCameraPermissionAndStart();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        releaseCamera("Activity onPause");
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseCamera("Activity onDestroy");
        decodeExecutor.shutdownNow();
        super.onDestroy();
    }

    private void ensureCameraPermissionAndStart() {
        final int grant = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA);
        logCameraPermissionState("ScanActivity.ensureCameraPermissionAndStart", grant);
        if (grant == PackageManager.PERMISSION_GRANTED) {
            cameraPermissionGranted = true;
            permissionRequestInFlight = false;
            MBoxLogManager.record("SCAN_PERMISSION", "系统 CAMERA 运行时权限：已授予；继续检查相机服务可用性");
            startCameraIfReady();
            return;
        }

        // If Android has expired a previous "Only this time" grant while the
        // app was in background, allow a fresh request when the scanner resumes.
        // This does not force persistence; the user must choose "while using the app".
        boolean grantWasPreviouslyAvailable = cameraPermissionGranted;
        cameraPermissionGranted = false;
        if (grantWasPreviouslyAvailable) {
            permissionRequestedThisInstance = false;
            MBoxLogManager.record("SCAN_PERMISSION", "检测到系统在后台期间撤销/过期了之前的 CAMERA 临时授权，将重新请求；建议选择‘使用应用期间允许’");
        }
        MBoxLogManager.record("SCAN_PERMISSION", "系统 CAMERA 运行时权限：未授予；不会把相机硬件/隐私开关异常误报为权限撤销");
        if (!permissionRequestInFlight && !permissionRequestedThisInstance && activityResumed) {
            permissionRequestInFlight = true;
            permissionRequestedThisInstance = true;
            MBoxLogManager.record("SCAN_PERMISSION", "通过 Android 原生 requestPermissions 请求 CAMERA");
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION);
        } else if (!permissionRequestInFlight && tvHint != null) {
            tvHint.setText("尚未获得相机权限。请在系统设置中允许 MBox 使用相机后返回此页面。");
        }
    }

    private void logCameraPermissionState(String reason, int permissionResult) {
        int appOpMode = Integer.MIN_VALUE;
        try {
            android.app.AppOpsManager appOps =
                    (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (appOps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                appOpMode = appOps.checkOpNoThrow(android.app.AppOpsManager.OPSTR_CAMERA,
                        android.os.Process.myUid(), getPackageName());
            }
        } catch (Throwable error) {
            android.util.Log.w("MBoxCameraPermission", "读取 CAMERA AppOps 状态失败", error);
        }
        String snapshot = "reason=" + reason + " package=" + getPackageName()
                + " uid=" + android.os.Process.myUid()
                + " sdk=" + Build.VERSION.SDK_INT
                + " targetSdk=" + getApplicationInfo().targetSdkVersion
                + " CAMERA_PERMISSION=" + permissionResult
                + " CAMERA_APP_OP=" + appOpMode;
        android.util.Log.i("MBoxCameraPermission", snapshot);
        MBoxLogManager.record("SCAN_PERMISSION", snapshot);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_CAMERA_PERMISSION) return;
        permissionRequestInFlight = false;
        // 以系统实时检查为准，不单凭回调数组推断权限，避免定制 ROM 返回值与实际状态不一致。
        int currentCameraGrant = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA);
        cameraPermissionGranted = currentCameraGrant == PackageManager.PERMISSION_GRANTED;
        logCameraPermissionState("ScanActivity.onRequestPermissionsResult", currentCameraGrant);
        MBoxLogManager.record("SCAN_PERMISSION", "原生权限回调，当前 CAMERA="
                + (cameraPermissionGranted ? "GRANTED" : "DENIED"));
        if (cameraPermissionGranted) {
            startCameraIfReady();
        } else {
            if (tvHint != null) tvHint.setText("系统当前返回相机权限未授予。请在系统设置中选择“使用应用期间允许”；不要选择“仅这一次”，否则 Android 可能在应用离开前台后自动撤销本次授权。");
            Toast.makeText(this, "系统当前未向 MBox 授予 CAMERA 权限", Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ SurfaceHolder lifecycle

    @Override
    public void surfaceCreated(@NonNull SurfaceHolder holder) {
        previewHolder = holder;
        surfaceReady = holder.getSurface() != null && holder.getSurface().isValid();
        MBoxLogManager.record("SCAN_SURFACE", "SurfaceView surfaceCreated valid=" + surfaceReady);
        startCameraIfReady();
    }

    @Override
    public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
        previewHolder = holder;
        surfaceReady = holder.getSurface() != null && holder.getSurface().isValid();
        MBoxLogManager.record("SCAN_SURFACE", "SurfaceView surfaceChanged " + width + "x" + height
                + " format=" + format + " valid=" + surfaceReady);
        if (camera == null) startCameraIfReady();
    }

    @Override
    public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
        surfaceReady = false;
        MBoxLogManager.record("SCAN_SURFACE", "SurfaceView surfaceDestroyed");
        releaseCamera("SurfaceView surface destroyed");
    }

    // ------------------------------------------------------------------ Camera1 continuous preview

    private void startCameraIfReady() {
        if (!activityResumed || !surfaceReady || !cameraPermissionGranted || resultShown
                || isFinishing() || isDestroyed() || camera != null || cameraStarting) return;
        if (preview == null || previewHolder == null || previewHolder.getSurface() == null
                || !previewHolder.getSurface().isValid()) {
            MBoxLogManager.record("SCAN_CAMERA", "SurfaceView Surface 尚未有效，暂不打开摄像头");
            return;
        }

        cameraStarting = true;
        final int generation = ++cameraGeneration;
        try {
            int cameraId = findBackCameraId();
            MBoxLogManager.record("SCAN_CAMERA", "准备打开 Camera1 id=" + cameraId
                    + " permission=" + ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA));
            camera = cameraId >= 0 ? Camera.open(cameraId) : Camera.open();
            if (camera == null) throw new IllegalStateException("Camera.open 返回 null");

            Camera.Parameters parameters = camera.getParameters();
            int displayOrientation = getCameraDisplayOrientation(cameraId);
            // 以真正的预览卡片尺寸选取相机流，而不是用整块屏幕比例；这样头部/底部 UI
            // 不会影响预览比例，也能最大限度减少裁切和黑边。
            View previewRegion = preview == null ? null : (View) preview.getParent();
            int regionWidth = previewRegion == null ? 0 : previewRegion.getWidth();
            int regionHeight = previewRegion == null ? 0 : previewRegion.getHeight();
            android.util.DisplayMetrics displayMetrics = getResources().getDisplayMetrics();
            if (regionWidth <= 0) regionWidth = displayMetrics.widthPixels;
            if (regionHeight <= 0) regionHeight = displayMetrics.heightPixels;
            float displayRatio = regionWidth / (float) Math.max(1, regionHeight);
            float sensorTargetRatio = (displayOrientation == 90 || displayOrientation == 270)
                    ? 1f / displayRatio : displayRatio;
            List<Integer> formats = parameters.getSupportedPreviewFormats();
            if (formats != null && formats.contains(ImageFormat.NV21)) {
                parameters.setPreviewFormat(ImageFormat.NV21);
            } else if (parameters.getPreviewFormat() != ImageFormat.NV21) {
                throw new IllegalStateException("当前 Camera1 不支持 NV21 预览格式，无法安全读取二维码帧");
            }

            Camera.Size best = choosePreviewSize(parameters.getSupportedPreviewSizes(), sensorTargetRatio);
            if (best == null) throw new IllegalStateException("摄像头没有可用预览尺寸");
            parameters.setPreviewSize(best.width, best.height);
            List<String> focusModes = parameters.getSupportedFocusModes();
            if (focusModes != null) {
                if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focusModes.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            camera.setParameters(parameters);
            camera.setDisplayOrientation(displayOrientation);
            previewWidth = best.width;
            previewHeight = best.height;
            float displayAspectRatio = (displayOrientation == 90 || displayOrientation == 270)
                    ? previewHeight / (float) previewWidth
                    : previewWidth / (float) previewHeight;
            preview.setAspectRatio(displayAspectRatio);
            preview.setCropToFill(true);
            MBoxLogManager.record("SCAN_PREVIEW", "相机预览比例=" + displayAspectRatio
                    + " rotation=" + displayOrientation + "，SurfaceView 普通窗口层级，view="
                    + (preview == null ? "null" : preview.getWidth() + "x" + preview.getHeight()));
            previewFrameCount.set(0L);
            watchdogRestartCount = 0;
            camera.setPreviewDisplay(previewHolder);
            camera.setPreviewCallback(this);
            camera.startPreview();
            cameraStarting = false;

            MBoxLogManager.record("SCAN_CAMERA", "Camera1 startPreview 成功，输出到 SurfaceView，实时回调尺寸="
                    + previewWidth + "x" + previewHeight + " format=NV21");
            if (tvHint != null) tvHint.setText("正在启动摄像头，请将二维码放入扫描框");
            schedulePreviewWatchdog(generation);
        } catch (Throwable error) {
            cameraStarting = false;
            MBoxLogManager.recordException("SCAN_CAMERA", "Camera1 摄像头启动失败", error);
            releaseCamera("camera start failed");
            showCameraFailure(error);
        }
    }

    private int findBackCameraId() {
        int count = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        int firstAvailable = count > 0 ? 0 : -1;
        for (int i = 0; i < count; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return i;
        }
        return firstAvailable;
    }

    /** 按相机传感器方向和当前屏幕方向计算预览旋转，不强制把电视屏幕切成竖屏。 */
    private int getCameraDisplayOrientation(int cameraId) {
        int resolvedId = cameraId >= 0 ? cameraId : 0;
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(resolvedId, info);
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        int degrees;
        switch (rotation) {
            case android.view.Surface.ROTATION_90: degrees = 90; break;
            case android.view.Surface.ROTATION_180: degrees = 180; break;
            case android.view.Surface.ROTATION_270: degrees = 270; break;
            case android.view.Surface.ROTATION_0:
            default: degrees = 0; break;
        }
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            int result = (info.orientation + degrees) % 360;
            return (360 - result) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    private Camera.Size choosePreviewSize(List<Camera.Size> sizes, float targetAspectRatio) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        double bestScore = Double.MAX_VALUE;
        if (targetAspectRatio <= 0f || Float.isNaN(targetAspectRatio) || Float.isInfinite(targetAspectRatio)) {
            targetAspectRatio = 16f / 9f;
        }
        for (Camera.Size size : sizes) {
            if (size.width <= 0 || size.height <= 0 || size.width > 1920 || size.height > 1440) continue;
            double ratioError = Math.abs((size.width / (double) size.height) - targetAspectRatio);
            // Prefer a large but decoder-friendly frame. Matching the display orientation first
            // avoids letterboxing a 4:3 stream inside a wide TV viewport when 16:9 is available.
            double resolutionPenalty = Math.abs(size.width - 1280) * 0.08
                    + Math.abs(size.height - 720) * 0.08;
            double score = ratioError * 4000.0 + resolutionPenalty;
            if (score < bestScore) {
                bestScore = score;
                best = size;
            }
        }
        return best != null ? best : sizes.get(0);
    }

    private void schedulePreviewWatchdog(final int generation) {
        final long frameSnapshot = previewFrameCount.get();
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (generation != cameraGeneration || !activityResumed || resultShown || camera == null) return;
                long delta = previewFrameCount.get() - frameSnapshot;
                boolean validSurface = previewHolder != null && previewHolder.getSurface() != null
                        && previewHolder.getSurface().isValid();
                if (delta < 3L || !validSurface) {
                    MBoxLogManager.record("SCAN_WATCHDOG", "相机预览帧停滞 callbackDelta=" + delta
                            + " surfaceValid=" + validSurface + "，尝试重新启动 Camera1 预览");
                    if (watchdogRestartCount < 2) {
                        watchdogRestartCount++;
                        restartCameraPreview(generation);
                    } else {
                        MBoxLogManager.record("SCAN_WATCHDOG", "连续两次重启仍未收到连续预览帧，停止相机并提示检查驱动");
                        releaseCamera("preview frames stalled after retry");
                        showCameraFailure(new IllegalStateException("摄像头预览只输出首帧，设备 Camera HAL 未继续提供帧"));
                    }
                } else {
                    schedulePreviewWatchdog(generation);
                }
            }
        }, PREVIEW_WATCHDOG_INTERVAL_MS);
    }

    private void restartCameraPreview(int generation) {
        if (generation != cameraGeneration || camera == null || !surfaceReady || !activityResumed) return;
        try {
            camera.setPreviewCallback(null);
            try { camera.stopPreview(); } catch (Throwable ignored) { }
            if (previewHolder == null || previewHolder.getSurface() == null
                    || !previewHolder.getSurface().isValid()) {
                throw new IllegalStateException("SurfaceView Surface 已失效");
            }
            camera.setPreviewDisplay(previewHolder);
            previewFrameCount.set(0L);
            camera.setPreviewCallback(this);
            camera.startPreview();
            int nextGeneration = ++cameraGeneration;
            MBoxLogManager.record("SCAN_WATCHDOG", "Camera1 预览已重新启动");
            schedulePreviewWatchdog(nextGeneration);
        } catch (Throwable error) {
            MBoxLogManager.recordException("SCAN_WATCHDOG", "Camera1 预览重启失败", error);
            releaseCamera("preview watchdog failed");
            showCameraFailure(error);
        }
    }

    @Override
    public void onPreviewFrame(final byte[] data, final Camera source) {
        if (data == null || source == null || source != camera || resultShown) return;
        long count = previewFrameCount.incrementAndGet();
        if (count >= 3L) watchdogRestartCount = 0;
        if (count == 1L) {
            MBoxLogManager.record("SCAN_PREVIEW", "Camera1 已收到第一帧 PreviewCallback，SurfaceView 正在显示相机原生预览流");
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    if (tvHint != null && !resultShown) tvHint.setText("摄像头画面已启动，请将二维码放入扫描框");
                }
            });
        } else if (count % 150L == 0L) {
            MBoxLogManager.record("SCAN_PREVIEW", "Camera1 预览帧持续刷新 count=" + count);
        }
        if (!decoding.compareAndSet(false, true)) return;
        final byte[] frame = data.clone();
        final int width = previewWidth;
        final int height = previewHeight;
        try {
            decodeExecutor.execute(new Runnable() {
                @Override public void run() {
                    try {
                        PlanarYUVLuminanceSource luminance = new PlanarYUVLuminanceSource(
                                frame, width, height, 0, 0, width, height, false);
                        decodeFrame(luminance);
                    } catch (Throwable error) {
                        MBoxLogManager.recordException("SCAN_DECODE", "Camera1 YUV 帧解码异常", error);
                    } finally {
                        reader.reset();
                        decoding.set(false);
                    }
                }
            });
        } catch (Throwable error) {
            decoding.set(false);
            MBoxLogManager.recordException("SCAN_DECODE", "提交二维码帧解码任务失败", error);
        }
    }

    private void decodeFrame(PlanarYUVLuminanceSource original) {
        com.google.zxing.LuminanceSource luminance = original;
        for (int rotation = 0; rotation < 4 && !resultShown; rotation++) {
            try {
                Result result = reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(luminance)));
                if (result != null && !TextUtils.isEmpty(result.getText())) {
                    final String text = result.getText().trim();
                    mainHandler.post(new Runnable() {
                        @Override public void run() { onQrDecoded(text); }
                    });
                    return;
                }
            } catch (NotFoundException ignored) {
                // 当前方向没有二维码，继续尝试旋转。
            } finally {
                reader.reset();
            }
            if (!luminance.isRotateSupported()) break;
            luminance = luminance.rotateCounterClockwise();
        }
    }

    private void onQrDecoded(String value) {
        if (resultShown || TextUtils.isEmpty(value)) return;
        String portUrl = PortActivity.normalizePortUrl(value);
        if (TextUtils.isEmpty(portUrl)) {
            MBoxLogManager.record("SCAN", "二维码已解码，但内容不是有效的 TVBox 端口地址");
            Toast.makeText(this, "二维码内容不是有效的 TVBox 端口地址", Toast.LENGTH_LONG).show();
            if (tvHint != null) tvHint.setText("未识别到有效端口地址，请重新扫描");
            return;
        }
        resultShown = true;
        MBoxLogManager.record("SCAN", "成功识别 TVBox 端口二维码");
        releaseCamera("QR decoded");
        Intent intent = new Intent(this, PortActivity.class);
        intent.putExtra(PortActivity.EXTRA_PORT_URL, portUrl);
        startActivity(intent);
        finish();
    }

    private void showCameraFailure(Throwable error) {
        final String detail = error == null ? "未知错误" : error.getMessage();
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (tvHint != null) {
                    tvHint.setText("相机已获得权限，但预览启动失败：" + (TextUtils.isEmpty(detail) ? "请检查设备相机驱动" : detail));
                }
                Toast.makeText(ScanActivity.this, "摄像头启动失败，请检查相机是否被其他应用占用", Toast.LENGTH_LONG).show();
            }
        });
    }

    private void releaseCamera(String reason) {
        cameraGeneration++;
        cameraStarting = false;
        Camera old = camera;
        camera = null;
        previewWidth = 0;
        previewHeight = 0;
        if (old != null) {
            try { old.setPreviewCallback(null); } catch (Throwable ignored) { }
            try { old.stopPreview(); } catch (Throwable ignored) { }
            try { old.release(); } catch (Throwable ignored) { }
            MBoxLogManager.record("SCAN_CAMERA", "Camera1 已释放：" + reason);
        }
    }
}

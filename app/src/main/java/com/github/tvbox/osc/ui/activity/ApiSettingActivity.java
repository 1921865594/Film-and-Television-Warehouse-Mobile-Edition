package com.github.tvbox.osc.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.ui.dialog.ConfirmClearDialog;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MBoxLogManager;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.util.MotionCompat;
import com.github.tvbox.osc.util.ShortDramaConfig;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.orhanobut.hawk.Hawk;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.StringCallback;
import com.lzy.okgo.model.Response;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import com.github.tvbox.osc.util.GlassTip;
import com.github.tvbox.osc.ui.activity.vod.ShortDramaSourceActivity;
/**
 * 「数据源地址」页面：编辑点播 / 直播地址、本地配置文件导入，以及历史配置列表。
 * 历史配置记录在 {@link HawkConfig#API_HISTORY} 与 {@link HawkConfig#LIVE_API_HISTORY}，
 * 最新的排在最前面，可直接点选切换。
 */
public class ApiSettingActivity extends BaseActivity {

    private static final int REQUEST_LOCAL_CONFIG = 3001;

    private EditText inputApi;
    private EditText inputLive;
    private LinearLayout historyContainer;
    private TextView tvDramaSourceValue;
    private boolean selectLocalLive;

    private TextView btnMultiRepo;
    private LinearLayout multiRepoContainer;
    private final ArrayList<String> multiRepoLines = new ArrayList<>();
    private String multiRepoRequestUrl = "";
    private String multiRepoSelectedUrl = "";
    private boolean multiRepoExpanded;
    private long multiRepoRequestId;

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_api_setting;
    }

    @Override
    public void finish() {
        // 从「我的」页进来的共享轴返回转场（BaseActivity 里统一管理）
        applyMineBackTransition();
    }

    @Override
    protected boolean shouldRefreshAutoSize() {
        return true;
    }

    @Override
    protected void init() {
        // 输入框页：bottom 取 max(navigationBars, ime)，键盘弹出时列表可滚到底
        applyImeInsetsToContentRoot();
        inputApi = findViewById(R.id.inputApi);
        inputLive = findViewById(R.id.inputLive);
        historyContainer = findViewById(R.id.historyContainer);
        btnMultiRepo = findViewById(R.id.btnMultiRepo);
        multiRepoContainer = findViewById(R.id.multiRepoContainer);
        findViewById(R.id.ivBack).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                onBackPressed();
            }
        });
        findViewById(R.id.tvSave).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                save();
            }
        });
        bindPressable(R.id.btnPickApi, new Runnable() {
            @Override
            public void run() {
                openLocalConfig(false);
            }
        });
        bindPressable(R.id.btnPickLive, new Runnable() {
            @Override
            public void run() {
                openLocalConfig(true);
            }
        });
        bindPressable(R.id.btnPermission, new Runnable() {
            @Override
            public void run() {
                requestStoragePermission();
            }
        });
        bindPressable(R.id.rowDramaSource, new Runnable() {
            @Override
            public void run() {
                jumpActivity(ShortDramaSourceActivity.class);
            }
        });
        findViewById(R.id.tvClearHistory).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                clearHistory();
            }
        });
        btnMultiRepo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                FastClickCheckUtil.check(v);
                multiRepoExpanded = !multiRepoExpanded;
                multiRepoContainer.setVisibility(multiRepoExpanded ? View.VISIBLE : View.GONE);
                updateMultiRepoButtonText();
            }
        });

        inputApi.setText(Hawk.get(HawkConfig.API_URL, ""));
        inputLive.setText(Hawk.get(HawkConfig.LIVE_API_URL, ""));
        restoreSavedMultiRepoState();

        tvDramaSourceValue = findViewById(R.id.tvDramaSourceValue);
        refreshDramaSourceValue();

        buildHistory();
    }

    /**
     * 只有已经保存过多仓入口并解析出线路时才恢复展开按钮。
     * 不在输入框输入过程中自动请求，避免未点击保存就触发解析。
     */
    private void restoreSavedMultiRepoState() {
        String current = inputApi.getText() == null ? "" : inputApi.getText().toString().trim();
        ArrayList<String> saved = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        String source = Hawk.get(HawkConfig.API_LINE_SOURCE, "");
        if (saved != null && saved.size() > 1
                && (current.equals(source) || HistoryHelper.isApiLineUrl(current))) {
            showMultiRepoLines(saved, source, true);
        } else {
            btnMultiRepo.setVisibility(View.GONE);
            multiRepoContainer.setVisibility(View.GONE);
        }
    }

    private String getMultiRepoLinesKey(String url) {
        return HawkConfig.API_MULTI_LINES_PREFIX + MD5.encode(url == null ? "" : url);
    }

    private boolean isKnownMultiRepo(String url) {
        if (TextUtils.isEmpty(url)) return false;
        if (HistoryHelper.isApiLineSource(url)) return true;
        ArrayList<String> known = Hawk.get(HawkConfig.API_MULTI_HISTORY, new ArrayList<String>());
        return known != null && known.contains(url);
    }

    private void rememberMultiRepo(String url) {
        if (TextUtils.isEmpty(url)) return;
        ArrayList<String> known = Hawk.get(HawkConfig.API_MULTI_HISTORY, new ArrayList<String>());
        if (known == null) known = new ArrayList<>();
        known.remove(url);
        known.add(0, url);
        while (known.size() > 100) known.remove(known.size() - 1);
        Hawk.put(HawkConfig.API_MULTI_HISTORY, known);
    }

    private void forgetMultiRepo(String url) {
        ArrayList<String> known = Hawk.get(HawkConfig.API_MULTI_HISTORY, new ArrayList<String>());
        if (known != null && known.remove(url)) Hawk.put(HawkConfig.API_MULTI_HISTORY, known);
    }

    /**
     * 保存按钮或历史配置点击时才检测是否为多仓入口。
     * fromHistory=true：识别为多仓时只展示线路，不切换当前数据源；普通单仓历史则照常应用。
     * fromHistory=false：先写入历史；识别为多仓时仅保存入口及线路，不自动选择单仓。
     */
    private void resolveApiEntry(final String url, final String live, final boolean fromHistory) {
        if (TextUtils.isEmpty(url) || isFinishing()) return;
        final long requestId = ++multiRepoRequestId;
        multiRepoRequestUrl = url;
        clearMultiRepoDisplay();

        if (!fromHistory) {
            // 多仓入口本身必须出现在历史配置中；单仓入口后续 applyApi 会去重。
            HistoryHelper.setApiHistory(url);
            buildHistory();
        }

        final boolean wasKnownMultiRepo = isKnownMultiRepo(url);
        final String linesCacheKey = getMultiRepoLinesKey(url);
        ArrayList<String> cachedLines = Hawk.get(linesCacheKey, new ArrayList<String>());
        if (cachedLines == null || cachedLines.size() <= 1) {
            // 兼容旧版本只保存了 API_LINE_LIST / API_LINE_SOURCE 的单组多仓数据。
            String legacySource = Hawk.get(HawkConfig.API_LINE_SOURCE, "");
            if (url.equals(legacySource)) {
                ArrayList<String> legacyLines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
                if (legacyLines != null && legacyLines.size() > 1) {
                    cachedLines = legacyLines;
                    Hawk.put(linesCacheKey, legacyLines);
                    rememberMultiRepo(url);
                }
            }
        }
        if (cachedLines != null && cachedLines.size() > 1) {
            showMultiRepoLines(cachedLines, url, true);
            GlassTip.show(this, fromHistory ? "已解析历史多仓线路" : "多仓入口已保存，请展开选择单仓线路");
            return;
        }

        MBoxLogManager.record("MULTI_REPO", (fromHistory ? "历史配置点击，开始解析多仓入口: " : "保存后开始解析多仓入口: ") + url);
        try {
            OkGo.<String>get(url)
                    .tag(this)
                    .execute(new StringCallback() {
                        @Override
                        public void onSuccess(Response<String> response) {
                            if (isFinishing() || requestId != multiRepoRequestId) return;
                            String body = response == null ? null : response.body();
                            ArrayList<String> parsed = ApiConfig.get().parseApiCollectionForUi(body);
                            if (parsed.size() > 1) {
                                Hawk.put(linesCacheKey, parsed);
                                rememberMultiRepo(url);
                                showMultiRepoLines(parsed, url, true);
                                MBoxLogManager.record("MULTI_REPO", "识别到多仓入口，单仓线路数量=" + parsed.size());
                                GlassTip.show(ApiSettingActivity.this,
                                        fromHistory ? "历史多仓线路已解析，请展开选择" : "多仓入口已保存，请展开选择单仓线路");
                            } else {
                                forgetMultiRepo(url);
                                Hawk.put(linesCacheKey, new ArrayList<String>());
                                if (url.equals(Hawk.get(HawkConfig.API_LINE_SOURCE, ""))) {
                                    HistoryHelper.clearApiLineList();
                                }
                                MBoxLogManager.record("MULTI_REPO", "该地址不是包含多个 urls 的多仓接口，按普通单仓处理");
                                clearMultiRepoDisplay();
                                // 普通数据源历史点击时才切换；保存操作也应用普通单仓。
                                applyApi(url, fromHistory ? "" : live, true);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            if (isFinishing() || requestId != multiRepoRequestId) return;
                            int code = response == null ? 0 : response.code();
                            String message = response == null ? "网络请求失败" : response.message();
                            MBoxLogManager.record("MULTI_REPO_ERROR", "多仓识别请求失败 code=" + code + " message=" + message);
                            ArrayList<String> fallbackLines = Hawk.get(linesCacheKey, new ArrayList<String>());
                            if (fallbackLines != null && fallbackLines.size() > 1) {
                                showMultiRepoLines(fallbackLines, url, true);
                                GlassTip.show(ApiSettingActivity.this, "网络暂不可用，已显示上次保存的多仓线路");
                            } else if (fromHistory && wasKnownMultiRepo) {
                                // 已确认是多仓的历史项不能在解析失败时误当成单仓切换。
                                GlassTip.show(ApiSettingActivity.this, "多仓接口暂时无法解析，请检查网络后重试");
                            } else {
                                // 请求失败无法区分普通单仓与多仓，不把父入口误切换为数据源。
                                clearMultiRepoDisplay();
                                GlassTip.show(ApiSettingActivity.this,
                                        "接口请求失败，地址已保留在历史配置中；请检查网络后重试");
                            }
                        }
                    });
        } catch (Throwable error) {
            if (requestId != multiRepoRequestId) return;
            MBoxLogManager.recordException("MULTI_REPO_ERROR", "提交多仓接口解析请求失败", error);
            // 请求未能发出时不能判断该地址是否为多仓，保持当前数据源不变。
            GlassTip.show(this, "接口解析请求失败，地址已保留在历史配置中；请检查网络后重试");
        }
    }

    private void clearMultiRepoDisplay() {
        multiRepoLines.clear();
        multiRepoSelectedUrl = "";
        multiRepoExpanded = false;
        btnMultiRepo.setVisibility(View.GONE);
        multiRepoContainer.removeAllViews();
        multiRepoContainer.setVisibility(View.GONE);
    }

    private void showMultiRepoLines(List<String> lines, String sourceUrl, boolean collapsed) {
        multiRepoLines.clear();
        if (lines != null) {
            for (String line : lines) {
                if (TextUtils.isEmpty(HistoryHelper.getApiLineUrl(line))) continue;
                multiRepoLines.add(line);
            }
        }
        if (multiRepoLines.size() <= 1) {
            btnMultiRepo.setVisibility(View.GONE);
            multiRepoContainer.setVisibility(View.GONE);
            return;
        }
        multiRepoRequestUrl = sourceUrl == null ? "" : sourceUrl;
        // 当前正在使用的单仓线路来自运行配置，不一定等于输入框中的多仓入口。
        String currentApi = Hawk.get(HawkConfig.API_URL, "");
        multiRepoSelectedUrl = "";
        for (String line : multiRepoLines) {
            if (currentApi.equals(HistoryHelper.getApiLineUrl(line))) {
                multiRepoSelectedUrl = currentApi;
                break;
            }
        }
        multiRepoContainer.removeAllViews();
        for (int i = 0; i < multiRepoLines.size(); i++) {
            final String line = multiRepoLines.get(i);
            final String lineName = HistoryHelper.getApiLineName(line);
            final String lineUrl = HistoryHelper.getApiLineUrl(line);
            if (i > 0) {
                View divider = new View(this);
                divider.setBackgroundColor(getResources().getColor(R.color.ui_divider));
                LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
                dividerParams.leftMargin = dp(14);
                dividerParams.rightMargin = dp(14);
                multiRepoContainer.addView(divider, dividerParams);
            }
            TextView row = new TextView(this);
            row.setText(lineName + "\n" + lineUrl);
            row.setTextColor(getResources().getColor(R.color.ui_text_primary));
            row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    getResources().getDimensionPixelSize(R.dimen.ts_16));
            row.setMaxLines(3);
            row.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(dp(18), dp(12), dp(18), dp(12));
            row.setMinHeight(dp(58));
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    FastClickCheckUtil.check(v);
                    inputApi.setText(lineUrl);
                    inputApi.setSelection(inputApi.getText().length());
                    multiRepoSelectedUrl = lineUrl;
                    multiRepoExpanded = false;
                    multiRepoContainer.setVisibility(View.GONE);
                    updateMultiRepoButtonText();
                    MBoxLogManager.record("MULTI_REPO", "用户选择单仓线路并立即切换数据源（不写入历史）: "
                            + lineName + " -> " + lineUrl);
                    // 只有用户明确选择单仓时，才把这组线路设为当前活动线路集合。
                    Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<String>(multiRepoLines));
                    Hawk.put(HawkConfig.API_LINE_SOURCE, multiRepoRequestUrl);
                    String live = inputLive.getText() == null ? "" : inputLive.getText().toString().trim();
                    applyApi(lineUrl, live, false);
                }
            });
            multiRepoContainer.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        btnMultiRepo.setVisibility(View.VISIBLE);
        multiRepoExpanded = !collapsed;
        multiRepoContainer.setVisibility(multiRepoExpanded ? View.VISIBLE : View.GONE);
        updateMultiRepoButtonText();
    }

    private void updateMultiRepoButtonText() {
        if (btnMultiRepo == null) return;
        String label = "多仓线路（" + multiRepoLines.size() + "）";
        if (!TextUtils.isEmpty(multiRepoSelectedUrl)) {
            for (String line : multiRepoLines) {
                if (multiRepoSelectedUrl.equals(HistoryHelper.getApiLineUrl(line))) {
                    label += " · 已选 " + HistoryHelper.getApiLineName(line);
                    break;
                }
            }
        }
        btnMultiRepo.setText(label + (multiRepoExpanded ? "　⌃" : "　⌄"));
    }

    /** 玻璃行 / 胶囊按钮统一按压反馈：整块轻微缩放，替代系统灰 ripple */
    private void bindPressable(int viewId, final Runnable action) {
        View view = findViewById(viewId);
        if (view == null) return;
        MotionCompat.attachPressScale(view);
        view.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                action.run();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从「短剧源」页回来时数量可能变了
        refreshDramaSourceValue();
    }

    private void refreshDramaSourceValue() {
        if (tvDramaSourceValue == null) return;
        int count = ShortDramaConfig.enabledCount();
        tvDramaSourceValue.setText(count > 0
                ? getString(R.string.short_drama_entry_value, count)
                : getString(R.string.short_drama_entry_none));
    }

    /* ============================ 保存 / 切换 ============================ */

    private void save() {
        String api = inputApi.getText().toString().trim();
        String live = inputLive.getText().toString().trim();
        if (TextUtils.isEmpty(api)) {
            GlassTip.show(this, "点播地址不能为空");
            return;
        }
        resolveApiEntry(api, live, false);
    }

    /**
     * @param record 是否写入历史配置
     */
    private void applyApi(final String api, String live, boolean record) {
        String oldApi = Hawk.get(HawkConfig.API_URL, "");
        if (!HistoryHelper.isApiLineHistory(api)) {
            HistoryHelper.clearApiLineList();
        }
        Hawk.put(HawkConfig.API_URL, api);
        Hawk.put(HawkConfig.LIVE_API_URL, TextUtils.isEmpty(live) ? api : live);
        if (record) {
            HistoryHelper.setApiHistory(api);
            if (!TextUtils.isEmpty(live)) {
                HistoryHelper.setLiveApiHistory(live);
            }
        }
        inputApi.setText(api);
        inputLive.setText(Hawk.get(HawkConfig.LIVE_API_URL, ""));
        buildHistory();
        if (!oldApi.equals(api)) {
            restartAppAfterConfigChanged();
        } else {
            GlassTip.show(this, "已保存");
        }
    }

    private void restartAppAfterConfigChanged() {
        GlassTip.show(this, "配置已切换，即将重新加载");
        try {
            SourceViewModel.clearRuntimeCache();
        } catch (Throwable ignore) {
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
                    if (intent == null) return;
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(intent);
                } catch (Throwable ignore) {
                }
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 1200);
    }

    /* ============================ 历史配置 ============================ */

    private void buildHistory() {
        if (historyContainer == null) return;
        historyContainer.removeAllViews();
        ArrayList<String> history = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
        String current = Hawk.get(HawkConfig.API_URL, "");
        if (history == null) history = new ArrayList<>();
        if (history.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有历史配置，保存一次后会自动记录");
            empty.setTextColor(getResources().getColor(R.color.ui_text_secondary));
            empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    getResources().getDimensionPixelSize(R.dimen.ts_16));
            int padH = dp(14);
            int padV = dp(16);
            empty.setPadding(padH, padV, padH, padV);
            historyContainer.addView(empty);
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < history.size(); i++) {
            final String api = history.get(i);
            if (i > 0) historyContainer.addView(makeDivider());
            View row = inflater.inflate(R.layout.item_api_history_row, historyContainer, false);
            ((TextView) row.findViewById(R.id.tvApi)).setText(api);
            row.findViewById(R.id.tvCurrent).setVisibility(api.equals(current) ? View.VISIBLE : View.GONE);
            MotionCompat.attachPressScale(row);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    FastClickCheckUtil.check(v);
                    inputApi.setText(api);
                    inputApi.setSelection(inputApi.getText().length());
                    resolveApiEntry(api, "", true);
                }
            });
            row.findViewById(R.id.ivDel).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    FastClickCheckUtil.check(v);
                    removeHistory(api);
                }
            });
            historyContainer.addView(row);
        }
    }

    private void removeHistory(String api) {
        ArrayList<String> history = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
        if (history != null && history.remove(api)) {
            Hawk.put(HawkConfig.API_HISTORY, history);
        }
        buildHistory();
    }

    private void clearHistory() {
        ArrayList<String> history = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
        if (history == null || history.isEmpty()) {
            GlassTip.show(this, "历史配置为空");
            return;
        }
        ConfirmClearDialog dialog = new ConfirmClearDialog(mContext, "ApiHistory");
        dialog.setMessage("确定清空历史配置 ?");
        dialog.setOnConfirm(new Runnable() {
            @Override
            public void run() {
                Hawk.put(HawkConfig.API_HISTORY, new ArrayList<String>());
                buildHistory();
            }
        });
        dialog.show();
    }

    private View makeDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(getResources().getColor(R.color.ui_divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
        // 左右缩进对齐行内边距（14dp），与「我的」分组列表的分隔线一致
        lp.leftMargin = dp(14);
        lp.rightMargin = dp(14);
        divider.setLayoutParams(lp);
        return divider;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /* ============================ 本地文件 / 权限 ============================ */

    private void requestStoragePermission() {
        // 分区存储下文件走应用私有目录 + SAF，不再需要公共存储权限，仅作提示
        GlassTip.show(this, "当前系统无需存储权限");
    }

    private void openLocalConfig(boolean live) {
        selectLocalLive = live;
        openLocalFileActivity(live);
    }

    private void openLocalFileActivity(boolean live) {
        Intent intent = new Intent(mContext, LocalFileActivity.class);
        intent.putExtra(LocalFileActivity.EXTRA_LIVE, live);
        startActivityForResult(intent, REQUEST_LOCAL_CONFIG);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_LOCAL_CONFIG || resultCode != Activity.RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        String api = localConfigToApi(data.getData());
        if (TextUtils.isEmpty(api)) {
            GlassTip.show(this, "读取本地配置失败");
            return;
        }
        if (selectLocalLive) {
            inputLive.setText(api);
        } else {
            inputApi.setText(api);
        }
    }

    private String localConfigToApi(Uri uri) {
        // 分区存储下不能再从 SAF 的 content:// Uri 拼出公共存储真实路径；
        // 统一把文件复制到应用私有根下的 config/，再生成 clan://localhost 映射 URL。
        String path = copyUriToLocalConfig(uri);
        if (TextUtils.isEmpty(path)) return "";
        String storageRoot = FileUtils.getRootPath();
        if (path.startsWith(storageRoot)) {
            return "clan://localhost/" + path.substring(storageRoot.length()).replaceFirst("^/+", "");
        }
        return "";
    }

    private String getPathFromUri(Uri uri) {
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return uri.getPath();
            }
            // 分区存储下 content:// 文档 Uri 无法还原为可直读的公共存储路径，
            // 交由 copyUriToLocalConfig 复制到私有目录处理。
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String copyUriToLocalConfig(Uri uri) {
        InputStream input = null;
        FileOutputStream output = null;
        try {
            input = getContentResolver().openInputStream(uri);
            if (input == null) return "";
            File dir = new File(FileUtils.getRootPath(), "config");
            if (!dir.exists()) dir.mkdirs();
            File file = new File(dir, getDisplayName(uri));
            output = new FileOutputStream(file);
            byte[] buffer = new byte[8192];
            int length;
            while ((length = input.read(buffer)) != -1) {
                output.write(buffer, 0, length);
            }
            return file.getAbsolutePath();
        } catch (Throwable th) {
            return "";
        } finally {
            try {
                if (output != null) output.close();
            } catch (Throwable ignored) {
            }
            try {
                if (input != null) input.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        multiRepoRequestId++;
        try { OkGo.getInstance().cancelTag(this); } catch (Throwable ignored) { }
        super.onDestroy();
    }

    private String getDisplayName(Uri uri) {
        String name = "local_config.json";
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String displayName = cursor.getString(index);
                    if (!TextUtils.isEmpty(displayName)) name = displayName;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return name;
    }
}

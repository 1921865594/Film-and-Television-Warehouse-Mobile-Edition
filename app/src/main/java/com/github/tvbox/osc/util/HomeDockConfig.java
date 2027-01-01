package com.github.tvbox.osc.util;

import android.text.TextUtils;

import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.List;

/**
 * Home bottom Dock visibility preferences. A checked item means that its entry is hidden.
 * The home and profile entries remain fixed; only drama, music and live are configurable.
 */
public final class HomeDockConfig {
    private static final String DRAMA = "drama";
    private static final String MUSIC = "music";
    private static final String LIVE = "live";
    private static boolean changed;

    private HomeDockConfig() {
    }

    public static boolean isDramaHidden() { return isHidden(DRAMA); }
    public static boolean isMusicHidden() { return isHidden(MUSIC); }
    public static boolean isLiveHidden() { return isHidden(LIVE); }

    public static boolean isDramaVisible() { return !isDramaHidden(); }
    public static boolean isMusicVisible() { return !isMusicHidden(); }
    public static boolean isLiveVisible() { return !isLiveHidden(); }

    public static void saveHidden(boolean drama, boolean music, boolean live) {
        StringBuilder value = new StringBuilder();
        if (drama) append(value, DRAMA);
        if (music) append(value, MUSIC);
        if (live) append(value, LIVE);
        Hawk.put(HawkConfig.HOME_DOCK_HIDDEN, value.toString());
        changed = true;
    }

    public static boolean consumeChanged() {
        boolean result = changed;
        changed = false;
        return result;
    }

    /** Human-readable summary for the appearance settings row. */
    public static String hiddenLabels() {
        List<String> labels = new ArrayList<>();
        if (isDramaHidden()) labels.add("短剧");
        if (isMusicHidden()) labels.add("音乐");
        if (isLiveHidden()) labels.add("直播");
        if (labels.isEmpty()) return "无";
        StringBuilder result = new StringBuilder();
        for (String label : labels) {
            if (result.length() > 0) result.append("、");
            result.append(label);
        }
        return result.toString();
    }

    private static void append(StringBuilder value, String item) {
        if (value.length() > 0) value.append(',');
        value.append(item);
    }

    private static boolean isHidden(String item) {
        String raw = Hawk.get(HawkConfig.HOME_DOCK_HIDDEN, "");
        if (TextUtils.isEmpty(raw)) return false;
        String[] items = raw.split(",");
        for (String value : items) {
            if (item.equals(value.trim())) return true;
        }
        return false;
    }
}

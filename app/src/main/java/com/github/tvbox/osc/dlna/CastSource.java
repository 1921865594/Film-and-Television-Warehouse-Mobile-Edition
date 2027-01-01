package com.github.tvbox.osc.dlna;

import java.io.Serializable;
import java.util.HashMap;

/** A playable candidate. Source metadata and URL resolution state are kept separately. */
public class CastSource implements Serializable {
    private final String url;
    private final HashMap<String, String> headers;
    private final String sourceName;
    private final String sourceKey;
    private final String playFlag;
    // true when this URL is already the exact resolved URL currently used by the player.
    // sourceKey/playFlag remain populated for next-episode source preference, but must not
    // force the current episode through the spider resolver a second time.
    private final boolean resolved;

    public CastSource(String url, HashMap<String, String> headers, String sourceName) {
        this(url, headers, sourceName, "", "", false);
    }

    public CastSource(String url, HashMap<String, String> headers, String sourceName,
                      String sourceKey, String playFlag) {
        this(url, headers, sourceName, sourceKey, playFlag, false);
    }

    public CastSource(String url, HashMap<String, String> headers, String sourceName,
                      String sourceKey, String playFlag, boolean resolved) {
        this.url = url == null ? "" : url;
        this.headers = headers == null ? new HashMap<String, String>() : new HashMap<>(headers);
        this.sourceName = sourceName == null ? "" : sourceName;
        this.sourceKey = sourceKey == null ? "" : sourceKey;
        this.playFlag = playFlag == null ? "" : playFlag;
        this.resolved = resolved;
    }

    public String getUrl() { return url; }
    public HashMap<String, String> getHeaders() { return new HashMap<>(headers); }
    public String getSourceName() { return sourceName; }
    public String getSourceKey() { return sourceKey; }
    public String getPlayFlag() { return playFlag; }
    public boolean isResolved() { return resolved; }
    public boolean needsResolution() { return !resolved && !sourceKey.isEmpty() && !playFlag.isEmpty(); }
}

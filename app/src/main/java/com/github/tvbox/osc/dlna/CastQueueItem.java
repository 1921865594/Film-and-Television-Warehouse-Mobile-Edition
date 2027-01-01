package com.github.tvbox.osc.dlna;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/** One item in the episode order currently displayed by the detail page. */
public class CastQueueItem implements Serializable {
    private final String title;
    private final ArrayList<CastSource> sources;

    public CastQueueItem(String title, List<CastSource> sources) {
        this.title = title == null ? "" : title;
        this.sources = new ArrayList<>();
        if (sources != null) this.sources.addAll(sources);
    }

    public String getTitle() { return title; }
    public List<CastSource> getSources() { return new ArrayList<>(sources); }
    public boolean isPlayable() { return !sources.isEmpty(); }
}

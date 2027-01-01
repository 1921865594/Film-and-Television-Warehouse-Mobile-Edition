package com.github.tvbox.osc.event;


public class DownloadEvent {
    /** 新增任务 */
    public static final int TYPE_ADD = 0;
    /** 任务状态 / 进度更新 */
    public static final int TYPE_UPDATE = 1;
    /** 任务被删除 */
    public static final int TYPE_REMOVE = 2;

    public int type;
    public Object obj;

    public DownloadEvent(int type, Object obj) {
        this.type = type;
        this.obj = obj;
    }
}

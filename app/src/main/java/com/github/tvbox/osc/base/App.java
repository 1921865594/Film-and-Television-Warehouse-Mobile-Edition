package com.github.tvbox.osc.base;

import android.app.Activity;
import android.app.Application;

import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.callback.EmptyCallback;
import com.github.tvbox.osc.callback.HomeSkeletonCallback;
import com.github.tvbox.osc.callback.LoadingCallback;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.util.AppManager;
import com.github.tvbox.osc.util.EpgUtil;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.videocache.VideoCacheManager;
import com.kingja.loadsir.core.LoadSir;
import com.orhanobut.hawk.Hawk;
import com.p2p.P2PClass;
import com.github.catvod.crawler.JsLoader;

import me.jessyan.autosize.AutoSizeConfig;
import me.jessyan.autosize.unit.Subunits;

/**
 * @author pj567
 * @date :2020/12/17
 * @description:
 */
public class App extends Application {
    private static App instance;

    private static P2PClass p;
    public static String burl;
    private static String dashData;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        // Install before Hawk, database, JNI and UI initialization so every early crash is captured.
        com.github.tvbox.osc.util.CrashLog.install(this);
        com.github.tvbox.osc.util.CrashLog.recordStartup("Application.onCreate begin");

        // Hawk is required by most settings. A failure is recorded; optional modules below are isolated.
        com.github.tvbox.osc.util.CrashLog.runStartupStep("Hawk/initParams", this::initParams);

        // These components are not required to inflate the first screen. A device-specific failure
        // must not terminate the entire process before HomeActivity can be displayed.
        com.github.tvbox.osc.util.CrashLog.runStartupStep("CloudCredentialStore.init",
                () -> com.github.tvbox.osc.ui.activity.CloudCredentialStore.init(this));
        com.github.tvbox.osc.util.CrashLog.runStartupStep("MBoxLogManager.initialize",
                () -> com.github.tvbox.osc.util.MBoxLogManager.initialize(this));
        com.github.tvbox.osc.util.CrashLog.runStartupStep("ThemeUtil.applyMode",
                com.github.tvbox.osc.util.ThemeUtil::applyMode);
        com.github.tvbox.osc.util.CrashLog.runStartupStep("OkGoHelper.init", OkGoHelper::init);
        com.github.tvbox.osc.util.CrashLog.runStartupStep("EpgUtil.init", EpgUtil::init);
        com.github.tvbox.osc.util.CrashLog.runStartupStep("ControlManager.init", () -> ControlManager.init(this));
        com.github.tvbox.osc.util.CrashLog.runStartupStep("VideoCacheManager.init", () -> VideoCacheManager.get(this));
        com.github.tvbox.osc.util.CrashLog.runStartupStep("AppDataManager.init", AppDataManager::init);
        com.github.tvbox.osc.util.CrashLog.runStartupStep("LoadSir.init", () -> LoadSir.beginBuilder()
                .addCallback(new EmptyCallback())
                .addCallback(new LoadingCallback())
                .addCallback(new HomeSkeletonCallback())
                .commit());
        com.github.tvbox.osc.util.CrashLog.runStartupStep("AutoSize.init", () ->
                AutoSizeConfig.getInstance().setCustomFragment(true).getUnitsManager()
                        .setSupportDP(true)
                        .setSupportSP(true)
                        .setSupportSubunits(Subunits.NONE));
        com.github.tvbox.osc.util.CrashLog.runStartupStep("PlayerHelper.init", PlayerHelper::init);

        // Do NOT load QuickJS JNI from Application.onCreate. Its native library is only needed
        // when a JS spider/music script is actually opened; the lazy loader handles that path.
        com.github.tvbox.osc.util.CrashLog.runStartupStep("FileUtils.cleanPlayerCache", FileUtils::cleanPlayerCache);
        com.github.tvbox.osc.util.CrashLog.recordStartup("Application.onCreate finished");
    }

    private void initParams() {
        // Hawk
        Hawk.init(this).build();
        Hawk.put(HawkConfig.DEBUG_OPEN, false);
        Hawk.put(HawkConfig.PLAYER_IS_LIVE, false);
        if (!Hawk.contains(HawkConfig.PLAY_TYPE)) {
            Hawk.put(HawkConfig.PLAY_TYPE, 2);
        } else if (Hawk.get(HawkConfig.PLAY_TYPE, 2) == 0) {
            Hawk.put(HawkConfig.PLAY_TYPE, 2);
        }
    }

    public static App getInstance() {
        return instance;
    }

    @Override
    public void onTerminate() {
        super.onTerminate();
        JsLoader.destroy();
    }


    private VodInfo vodInfo;
    public void setVodInfo(VodInfo vodinfo){
        this.vodInfo = vodinfo;
    }
    public VodInfo getVodInfo(){
        return this.vodInfo;
    }

    public static P2PClass getp2p() {
        try {
            if (p == null) {
                p = new P2PClass(FileUtils.getExternalCachePath());
            }
            return p;
        } catch (Exception e) {
            LOG.e(e.toString());
            return null;
        }
    }

    public Activity getCurrentActivity() {
        return AppManager.getInstance().currentActivity();
    }

    public void setDashData(String data) {
        dashData = data;
    }
    public String getDashData() {
        return dashData;
    }
}
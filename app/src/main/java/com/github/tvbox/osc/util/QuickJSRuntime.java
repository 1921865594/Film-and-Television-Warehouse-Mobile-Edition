package com.github.tvbox.osc.util;

import com.whl.quickjs.android.QuickJSLoader;

/** Loads QuickJS native code only when a JavaScript runtime is first requested. */
public final class QuickJSRuntime {
    private static volatile boolean initialized;
    private static volatile Throwable initializationError;

    private QuickJSRuntime() { }

    public static void ensureInitialized() {
        if (initialized) return;
        synchronized (QuickJSRuntime.class) {
            if (initialized) return;
            if (initializationError != null) {
                throw new IllegalStateException("QuickJS native runtime is unavailable", initializationError);
            }
            try {
                QuickJSLoader.init();
                initialized = true;
                CrashLog.recordStartup("QuickJS native library loaded on demand");
            } catch (Throwable error) {
                initializationError = error;
                CrashLog.recordFailure("QuickJSRuntime.ensureInitialized", error);
                throw new IllegalStateException("QuickJS native runtime is unavailable", error);
            }
        }
    }
}

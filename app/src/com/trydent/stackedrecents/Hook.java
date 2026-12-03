package com.trydent.stackedrecents;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/**
 * LSPosed entry point (modern libxposed API 102). Scope: the Moto launcher (com.motorola.launcher3),
 * which also hosts Overview (Recents). See {@link StackHooks}.
 */
public class Hook extends XposedModule {
    static final String TAG = "StackedRecents";
    static final String LAUNCHER = "com.motorola.launcher3";

    static volatile Hook instance;
    private String processName;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        instance = this;
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!LAUNCHER.equals(param.getPackageName()) || !LAUNCHER.equals(processName)) return;
        try {
            new StackHooks(this, param.getClassLoader()).install();
            log("launcher hooks installed");
        } catch (Throwable t) {
            log("install failed", t);
        }
    }

    static void log(String s) {
        Hook h = instance;
        if (h != null) h.log(Log.INFO, TAG, s);
        else Log.i(TAG, s);
    }

    static void log(String s, Throwable t) {
        Hook h = instance;
        if (h != null) h.log(Log.WARN, TAG, s, t);
        else Log.w(TAG, s, t);
    }
}

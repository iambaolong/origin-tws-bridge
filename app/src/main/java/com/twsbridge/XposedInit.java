package com.twsbridge;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 入口。作用域固定为 com.android.bluetooth（蓝牙 APEX 进程）。
 */
public class XposedInit implements IXposedHookLoadPackage {

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.bluetooth".equals(lpparam.packageName)) {
            return;
        }
        try {
            HookEngine.install(lpparam);
        } catch (Throwable t) {
            XposedBridge.log("[TWSBridge] install failed: " + t);
        }
    }
}

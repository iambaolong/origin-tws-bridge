package com.twsbridge;

import android.app.AndroidAppHelper;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 蓝牙进程内的诊断钩子：捕获 A2DP 连接、电量变化，并上报到模块应用。
 * 本版本只做观测与测试弹窗，不改写系统行为。
 */
final class HookEngine {

    private static final String TAG_LOG = "TWSBridge";
    private static final String PROVIDER = "content://" + DiagStore.AUTHORITY;
    private static final String ACTION_A2DP_STATE = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_BATTERY = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED";
    private static final String EXTRA_BATTERY = "android.bluetooth.device.extra.BATTERY_LEVEL";
    /** 模块应用发起的弹窗预览。 */
    private static final String ACTION_PREVIEW = "com.twsbridge.action.PREVIEW";
    /** 模块应用保存配置后通知清空图片缓存。 */
    private static final String ACTION_REFRESH = "com.twsbridge.action.REFRESH";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, Integer> BATTERY_CACHE = new ConcurrentHashMap<>();
    /** 跨进程读写统一走单线程，避免阻塞蓝牙进程主线程（弹窗动画掉帧的主因）。 */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "twsbridge-io");
        t.setPriority(Thread.NORM_PRIORITY);
        return t;
    });

    private static Context appContext;
    private static boolean receiverRegistered;
    private static String lastPopupAddress;
    private static long lastPopupTime;
    private static volatile SppBattery latestSppBattery;

    record SppBattery(String address, int left, int right, int lastConfirmedCase,
                      long caseConfirmedAt) {
        int caseForPopup(long requestedAt) {
            return caseConfirmedAt >= requestedAt ? lastConfirmedCase : -1;
        }
    }

    private HookEngine() {
    }

    static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        log("hook", "模块已加载 pid=" + Process.myPid() + " sdk=" + Build.VERSION.SDK_INT
                + " pkg=" + lpparam.packageName);
        probe(lpparam.classLoader);
        hookAdapterService(lpparam.classLoader);
        hookA2dpStateMachine(lpparam.classLoader);
        hookA2dpService(lpparam.classLoader);
        // 若注入时机晚于 AdapterService 创建，尝试直接取当前 Application。
        Context ctx = AndroidAppHelper.currentApplication();
        if (ctx != null) {
            initContext(ctx);
        }
    }

    private static void hookAdapterService(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.bluetooth.btservice.AdapterService", cl, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Context ctx = (Context) XposedHelpers.callMethod(
                                        param.thisObject, "getApplicationContext");
                                if (ctx != null) {
                                    initContext(ctx);
                                }
                            } catch (Throwable t) {
                                log("hook", "AdapterService 上下文获取失败: " + t);
                            }
                        }
                    });
            log("hook", "已挂接 AdapterService.onCreate");
        } catch (Throwable t) {
            log("hook", "AdapterService 挂接失败: " + t);
        }
    }

    private static void hookA2dpStateMachine(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.bluetooth.a2dp.A2dpStateMachine", cl,
                    "broadcastConnectionState", int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                int state = (Integer) param.args[0];
                                int prev = (Integer) param.args[1];
                                Object device = XposedHelpers.getObjectField(
                                        param.thisObject, "mDevice");
                                log("a2dp-sm", device + " " + stateName(prev) + " -> " + stateName(state));
                            } catch (Throwable t) {
                                log("a2dp-sm", "读取状态失败: " + t);
                            }
                        }
                    });
            log("hook", "已挂接 A2dpStateMachine.broadcastConnectionState");
        } catch (Throwable t) {
            log("hook", "A2dpStateMachine 挂接失败: " + t);
        }
    }

    private static void hookA2dpService(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.bluetooth.a2dp.A2dpService", cl,
                    "onConnectionStateChangedFromNative",
                    BluetoothDevice.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                BluetoothDevice device = (BluetoothDevice) param.args[0];
                                int state = (Integer) param.args[1];
                                int reason = (Integer) param.args[2];
                                log("a2dp-native", "device=" + device + " state=" + stateName(state)
                                        + " reason=" + reason);
                            } catch (Throwable t) {
                                log("a2dp-native", "解析失败: " + t);
                            }
                        }
                    });
            log("hook", "已挂接 A2dpService.onConnectionStateChangedFromNative");
        } catch (Throwable t) {
            log("hook", "A2dpService 挂接失败: " + t);
        }
    }

    private static synchronized void initContext(Context ctx) {
        if (appContext == null) {
            appContext = ctx.getApplicationContext();
            String info = "设备：" + Build.MANUFACTURER + " " + Build.MODEL
                    + " / Android " + Build.VERSION.RELEASE + " (" + Build.VERSION.SDK_INT + ")";
            log("hook", "上下文就绪，" + info);
            heartbeat(info);
            logAdapterState();
            syncBondedDevices();
        }
        registerReceiver();
    }

    private static void registerReceiver() {
        if (receiverRegistered || appContext == null) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_A2DP_STATE);
            filter.addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED");
            filter.addAction(ACTION_BATTERY);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(ACTION_PREVIEW);
            filter.addAction(ACTION_REFRESH);
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(deviceReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appContext.registerReceiver(deviceReceiver, filter);
            }
            receiverRegistered = true;
            log("hook", "蓝牙广播监听已注册");
        } catch (Throwable t) {
            log("hook", "广播注册失败: " + t);
        }
    }

    private static final BroadcastReceiver deviceReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                handleBroadcast(intent);
            } catch (Throwable t) {
                log("receiver", "处理广播失败: " + t);
            }
        }
    };

    private static void handleBroadcast(Intent intent) {
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        switch (action) {
            case ACTION_A2DP_STATE: {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                int prev = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1);
                log("a2dp", summary(device) + " " + stateName(prev) + " -> " + stateName(state));
                if (state == BluetoothProfile.STATE_CONNECTED && device != null) {
                    onA2dpConnected(device);
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    SamsungBudsLink.stop();
                }
                break;
            }
            case "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED": {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                log("hfp", summary(device) + " state=" + stateName(state));
                break;
            }
            case ACTION_BATTERY: {
                int level = intent.getIntExtra(EXTRA_BATTERY, -1);
                if (device != null) {
                    BATTERY_CACHE.put(device.getAddress(), level);
                    PopupView.updateBattery(device.getAddress(), level);
                }
                log("battery", summary(device) + " level=" + level);
                break;
            }
            case ACTION_PREVIEW: {
                String address = intent.getStringExtra("address");
                String name = intent.getStringExtra("name");
                if (appContext == null || address == null || address.isEmpty()) {
                    break;
                }
                int level = BATTERY_CACHE.getOrDefault(address, -1);
                log("preview", "预览弹窗 " + name + "/" + address);
                showPopup(address, name == null || name.isEmpty() ? address : name, level, true);
                break;
            }
            case ACTION_REFRESH:
                PopupView.clearCache();
                break;
            case BluetoothDevice.ACTION_ACL_CONNECTED:
                log("acl", "已连接 " + summary(device));
                syncBondedDevices();
                break;
            case BluetoothDevice.ACTION_ACL_DISCONNECTED:
                log("acl", "已断开 " + summary(device));
                SamsungBudsLink.stop();
                break;
            case BluetoothAdapter.ACTION_STATE_CHANGED: {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                log("adapter", "蓝牙状态 -> " + adapterStateName(state));
                if (state == BluetoothAdapter.STATE_OFF) {
                    SamsungBudsLink.stop();
                }
                break;
            }
            default:
                break;
        }
    }

    private static void onA2dpConnected(BluetoothDevice device) {
        String address = safeAddress(device);
        String name = safeName(device);
        int cached = BATTERY_CACHE.getOrDefault(address, -1);
        Integer raw = readBatteryLevel(device);
        int battery = raw != null && raw >= 0 ? raw : cached;
        String detail = "name=" + name + ", address=" + address
                + ", bond=" + bondName(device) + ", class=" + classInfo(device)
                + ", battery=" + battery + " (cached=" + cached
                + ", hidden=" + (raw == null ? "n/a" : raw) + ")";
        log("device", "A2DP 已连接 " + detail);
        noteDevice(name + " (" + address + ")");
        if (appContext == null) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (address.equals(lastPopupAddress) && now - lastPopupTime < 3000) {
            log("popup", "同一设备重复连接事件，跳过弹窗");
            return;
        }
        lastPopupAddress = address;
        lastPopupTime = now;
        showPopup(address, name, battery, false);
        if (isSamsungBuds(name)) {
            log("spp", "检测到三星耳机，开始读取左右/盒电量");
            SamsungBudsLink.start(device);
        }
    }

    static SppBattery sppBatteryFor(String address) {
        SppBattery battery = latestSppBattery;
        return battery != null && address.equals(battery.address()) ? battery : null;
    }

    static void onSppBattery(String address, int left, int right, int box, boolean inCase) {
        long receivedAt = SystemClock.elapsedRealtimeNanos();
        SppBattery previous = sppBatteryFor(address);
        boolean confirmed = inCase && box >= 0;
        latestSppBattery = new SppBattery(address, left, right,
                confirmed ? box : previous == null ? -1 : previous.lastConfirmedCase(),
                confirmed ? receivedAt : previous == null ? 0L : previous.caseConfirmedAt());
        log("spp", "电量 L=" + left + " R=" + right + " Case=" + box
                + (inCase ? "（在盒）" : "（离盒）")
                + (confirmed ? " · 已确认盒电量" : " · 未确认新盒电量"));
        PopupView.updateBatteries(address);
    }

    private static boolean isSamsungBuds(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.US);
        return lower.contains("galaxy buds") || lower.contains("samsung");
    }

    /** 由蓝牙进程按设备配置展示弹窗；电量未知时先占位，收到广播后刷新。 */
    private static void showPopup(final String address, final String fallbackName,
                                  final int battery, final boolean force) {
        final Context ctx = appContext;
        if (ctx == null) {
            return;
        }
        long requestedAt = SystemClock.elapsedRealtimeNanos();
        IO.execute(() -> {
            try {
                Bundle appCfg = callProvider("getConfig", null);
                if (!force && !appCfg.getBoolean(DiagStore.KEY_POPUP_ENABLED, false)) {
                    return;
                }
                Bundle cfg = deviceConfig(address);
                cfg.putInt(DiagStore.KEY_POPUP_STYLE,
                        appCfg.getInt(DiagStore.KEY_POPUP_STYLE, DiagStore.STYLE_TOP));
                PopupView.show(ctx, address, fallbackName, battery, cfg, requestedAt);
            } catch (Throwable t) {
                log("popup", "准备弹窗失败: " + t);
            }
        });
    }

    private static Bundle deviceConfig(String address) {
        Bundle args = new Bundle();
        args.putString(DiagStore.DEV_ADDRESS, address);
        return callProvider("getDeviceConfig", args);
    }

    /** 将系统已配对设备列表同步给模块应用，便于逐设备配置。 */
    private static void syncBondedDevices() {
        IO.execute(() -> {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter == null) {
                    return;
                }
                Set<BluetoothDevice> devices = adapter.getBondedDevices();
                StringBuilder sb = new StringBuilder();
                int count = 0;
                if (devices != null) {
                    for (BluetoothDevice item : devices) {
                        String address = safeAddress(item);
                        if (address == null || address.trim().isEmpty()) {
                            continue;
                        }
                        String name = safeName(item);
                        if (name == null || name.trim().isEmpty() || "?".equals(name)) {
                            name = address;
                        }
                        sb.append(address).append('\t')
                                .append(name.replace('\n', ' ')).append('\n');
                        count++;
                    }
                }
                Bundle b = new Bundle();
                b.putString("devices", sb.toString());
                callProvider("saveDevices", b);
                log("devices", "已同步配对设备 " + count + " 台");
            } catch (Throwable t) {
                log("devices", "同步配对设备失败: " + t);
            }
        });
    }

    private static void logAdapterState() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                log("adapter", "BluetoothAdapter=null");
                return;
            }
            int bonded = 0;
            try {
                bonded = adapter.getBondedDevices() != null ? adapter.getBondedDevices().size() : 0;
            } catch (Throwable ignored) {
            }
            log("adapter", "name=" + adapter.getName() + ", state=" + adapterStateName(adapter.getState())
                    + ", bonded=" + bonded);
        } catch (Throwable t) {
            log("adapter", "读取适配器失败: " + t);
        }
    }

    private static void probe(ClassLoader cl) {
        Class<?> a2dpService = XposedHelpers.findClassIfExists(
                "com.android.bluetooth.a2dp.A2dpService", cl);
        Class<?> a2dpSm = XposedHelpers.findClassIfExists(
                "com.android.bluetooth.a2dp.A2dpStateMachine", cl);
        Class<?> remoteDevices = XposedHelpers.findClassIfExists(
                "com.android.bluetooth.btservice.RemoteDevices", cl);
        Class<?> adapterService = XposedHelpers.findClassIfExists(
                "com.android.bluetooth.btservice.AdapterService", cl);
        log("probe", "A2dpService=" + (a2dpService != null)
                + ", A2dpStateMachine=" + (a2dpSm != null)
                + ", RemoteDevices=" + (remoteDevices != null)
                + ", AdapterService=" + (adapterService != null));

        if (a2dpService != null) {
            for (Method m : a2dpService.getDeclaredMethods()) {
                if (m.getName().toLowerCase(Locale.US).contains("connectionstate")) {
                    log("probe", "A2dpService#" + m.getName() + paramTypes(m));
                }
            }
        }
        if (remoteDevices != null) {
            for (Method m : remoteDevices.getDeclaredMethods()) {
                String n = m.getName().toLowerCase(Locale.US);
                if (n.contains("battery")) {
                    log("probe", "RemoteDevices#" + m.getName() + paramTypes(m));
                }
            }
        }
        try {
            Method battery = BluetoothDevice.class.getDeclaredMethod("getBatteryLevel");
            log("probe", "BluetoothDevice#getBatteryLevel 存在，返回类型="
                    + battery.getReturnType().getSimpleName());
        } catch (Throwable t) {
            log("probe", "BluetoothDevice#getBatteryLevel 不可用: " + t);
        }
    }

    private static Integer readBatteryLevel(BluetoothDevice device) {
        try {
            Object value = XposedHelpers.callMethod(device, "getBatteryLevel");
            if (value instanceof Integer) {
                return (Integer) value;
            }
        } catch (Throwable t) {
            log("battery", "反射 getBatteryLevel 失败: " + t);
        }
        return null;
    }

    // ---------- 对外通信 ----------

    static void log(final String tag, final String msg) {
        Log.i(TAG_LOG, tag + ": " + msg);
        IO.execute(() -> {
            try {
                Bundle b = new Bundle();
                b.putString("tag", tag);
                b.putString("msg", msg);
                callProvider("log", b);
            } catch (Throwable ignored) {
            }
        });
    }

    private static void heartbeat(final String info) {
        IO.execute(() -> {
            Bundle b = new Bundle();
            b.putInt("pid", Process.myPid());
            b.putString("info", info);
            callProvider("heartbeat", b);
        });
    }

    private static void noteDevice(final String device) {
        IO.execute(() -> {
            Bundle b = new Bundle();
            b.putString("device", device);
            callProvider("device", b);
        });
    }

    private static Bundle callProvider(String method, Bundle extras) {
        Context ctx = appContext;
        if (ctx == null) {
            try {
                ctx = AndroidAppHelper.currentApplication();
            } catch (Throwable ignored) {
            }
        }
        if (ctx == null) {
            return new Bundle();
        }
        try {
            Bundle result = ctx.getContentResolver()
                    .call(Uri.parse(PROVIDER), method, null, extras);
            return result != null ? result : new Bundle();
        } catch (Throwable t) {
            Log.w(TAG_LOG, "provider call failed: " + method + " " + t);
            return new Bundle();
        }
    }

    // ---------- 工具 ----------

    private static String summary(BluetoothDevice device) {
        if (device == null) {
            return "device=null";
        }
        return safeName(device) + "/" + safeAddress(device);
    }

    private static String safeName(BluetoothDevice device) {
        if (device == null) {
            return "?";
        }
        try {
            String name = device.getName();
            return name == null ? "?" : name;
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String safeAddress(BluetoothDevice device) {
        if (device == null) {
            return "?";
        }
        try {
            return device.getAddress();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String bondName(BluetoothDevice device) {
        try {
            switch (device.getBondState()) {
                case BluetoothDevice.BOND_BONDED:
                    return "bonded";
                case BluetoothDevice.BOND_BONDING:
                    return "bonding";
                case BluetoothDevice.BOND_NONE:
                default:
                    return "none";
            }
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String classInfo(BluetoothDevice device) {
        try {
            BluetoothClass cls = device.getBluetoothClass();
            if (cls == null) {
                return "?";
            }
            return String.format(Locale.US, "major=0x%02X,device=0x%03X",
                    cls.getMajorDeviceClass(), cls.getDeviceClass());
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String paramTypes(Method method) {
        StringBuilder sb = new StringBuilder("(");
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getSimpleName());
        }
        return sb.append(')').toString();
    }

    private static String stateName(int state) {
        switch (state) {
            case BluetoothProfile.STATE_DISCONNECTED:
                return "DISCONNECTED";
            case BluetoothProfile.STATE_CONNECTING:
                return "CONNECTING";
            case BluetoothProfile.STATE_CONNECTED:
                return "CONNECTED";
            case BluetoothProfile.STATE_DISCONNECTING:
                return "DISCONNECTING";
            default:
                return "UNKNOWN(" + state + ")";
        }
    }

    private static String adapterStateName(int state) {
        switch (state) {
            case BluetoothAdapter.STATE_OFF:
                return "OFF";
            case BluetoothAdapter.STATE_TURNING_ON:
                return "TURNING_ON";
            case BluetoothAdapter.STATE_ON:
                return "ON";
            case BluetoothAdapter.STATE_TURNING_OFF:
                return "TURNING_OFF";
            default:
                return "UNKNOWN(" + state + ")";
        }
    }
}

package com.twsbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 诊断与配置数据存储：开关、钩子心跳、事件日志、按设备的弹窗外观配置。
 * 由模块应用进程（MainActivity / DiagProvider）读写，注入进程通过 ContentProvider 写入。
 */
final class DiagStore {

    static final String AUTHORITY = "io.github.lomglong8888.origintwsbridge.diag";
    static final String PREFS = "diag";

    static final String KEY_LOG_ENABLED = "log_enabled";
    static final String KEY_POPUP_ENABLED = "popup_enabled";
    static final String KEY_POPUP_STYLE = "popup_style";

    /** 弹窗样式：顶部小卡片 / 底部大弹窗 / 自动（桌面用底部，其余用顶部）。 */
    static final int STYLE_TOP = 0;
    static final int STYLE_BOTTOM = 1;
    static final int STYLE_AUTO = 2;

    /** 设备配置 Bundle 键。 */
    static final String DEV_ADDRESS = "address";
    static final String DEV_NAME = "dev_name";
    static final String DEV_IMAGE = "dev_image";
    static final String DEV_POPUP_ENABLED = "dev_popup_enabled";

    /** SPP 实时电量（左 / 右 / 盒），仅在进程内传递，不落盘。 */
    static final String SPP_LEFT = "spp_left";
    static final String SPP_RIGHT = "spp_right";
    static final String SPP_CASE = "spp_case";

    private static final String LOG_FILE = "events.log";
    /** 日志文件上限：超过后丢弃前一半，只保留最近的记录。 */
    private static final long MAX_LOG_BYTES = 32 * 1024L;
    private static final int MAX_READ_CHARS = 12000;
    private static final Object LOCK = new Object();

    private DiagStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isLogEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_LOG_ENABLED, true);
    }

    static void setLogEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_LOG_ENABLED, enabled).apply();
    }

    static boolean isPopupEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_POPUP_ENABLED, false);
    }

    static int popupStyle(Context ctx) {
        return prefs(ctx).getInt(KEY_POPUP_STYLE, STYLE_TOP);
    }

    static void setConfig(Context ctx, boolean logEnabled, boolean popupEnabled, int popupStyle) {
        prefs(ctx).edit()
                .putBoolean(KEY_LOG_ENABLED, logEnabled)
                .putBoolean(KEY_POPUP_ENABLED, popupEnabled)
                .putInt(KEY_POPUP_STYLE, popupStyle)
                .apply();
    }

    static void log(Context ctx, String tag, String msg) {
        if (ctx == null || !isLogEnabled(ctx)) {
            return;
        }
        String time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        synchronized (LOCK) {
            try {
                File file = new File(ctx.getFilesDir(), LOG_FILE);
                String line = time + " [" + tag + "] " + msg + "\n";
                FileOutputStream out = new FileOutputStream(file, true);
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
                trimIfNeeded(file);
            } catch (Throwable ignored) {
            }
        }
        SharedPreferences p = prefs(ctx);
        p.edit().putInt("event_count", p.getInt("event_count", 0) + 1).apply();
    }

    private static void trimIfNeeded(File file) {
        if (file.length() <= MAX_LOG_BYTES) {
            return;
        }
        try {
            String text = readFile(file);
            int cut = text.indexOf('\n', text.length() / 2);
            if (cut < 0) {
                cut = text.length() / 2;
            }
            writeFile(file, text.substring(cut + 1));
        } catch (Throwable ignored) {
        }
    }

    static String readLog(Context ctx) {
        synchronized (LOCK) {
            try {
                File file = new File(ctx.getFilesDir(), LOG_FILE);
                if (!file.exists()) {
                    return "";
                }
                String text = readFile(file);
                return text.length() > MAX_READ_CHARS
                        ? text.substring(text.length() - MAX_READ_CHARS) : text;
            } catch (Throwable t) {
                return "读取日志失败: " + t;
            }
        }
    }

    static void clearLog(Context ctx) {
        synchronized (LOCK) {
            try {
                new File(ctx.getFilesDir(), LOG_FILE).delete();
            } catch (Throwable ignored) {
            }
            prefs(ctx).edit().putInt("event_count", 0).apply();
        }
    }

    static void noteHeartbeat(Context ctx, Bundle extras) {
        int pid = extras != null ? extras.getInt("pid", 0) : 0;
        String info = extras != null ? extras.getString("info", "") : "";
        prefs(ctx).edit()
                .putLong("hook_time", System.currentTimeMillis())
                .putInt("hook_pid", pid)
                .putString("hook_info", info)
                .apply();
    }

    static void noteDevice(Context ctx, String device) {
        prefs(ctx).edit().putString("last_device", device)
                .putLong("last_device_time", System.currentTimeMillis()).apply();
    }

    // ---------- 已配对设备列表 ----------

    /** 注入进程将系统已配对设备列表写入，格式每行 "地址\t名称"。 */
    static void saveDevices(Context ctx, String devices) {
        prefs(ctx).edit().putString("devices", devices == null ? "" : devices)
                .putLong("devices_time", System.currentTimeMillis()).apply();
    }

    static String readDevices(Context ctx) {
        return prefs(ctx).getString("devices", "");
    }

    // ---------- 按设备配置 ----------

    private static String addrKey(String address) {
        return address == null ? "" : address.trim().toUpperCase(Locale.US).replace(':', '_');
    }

    static File imageDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "images");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static String imageName(String address) {
        return addrKey(address) + ".img";
    }

    static File imageFile(Context ctx, String fileName) {
        return new File(imageDir(ctx), fileName);
    }

    private static String key(String address, String field) {
        return "dev." + addrKey(address) + "." + field;
    }

    static void setDevicePopupEnabled(Context ctx, String address, boolean enabled) {
        prefs(ctx).edit().putBoolean(key(address, DEV_POPUP_ENABLED), enabled).apply();
    }

    static Bundle deviceConfig(Context ctx, String address) {
        SharedPreferences p = prefs(ctx);
        Bundle b = new Bundle();
        b.putString(DEV_ADDRESS, address);
        b.putBoolean(DEV_POPUP_ENABLED, p.getBoolean(key(address, DEV_POPUP_ENABLED), false));
        b.putString(DEV_NAME, p.getString(key(address, "name"), ""));
        String image = p.getString(key(address, "image"), "");
        b.putString(DEV_IMAGE, image.isEmpty()
                ? "" : "content://" + AUTHORITY + "/image/" + image);
        if (!image.isEmpty() && !imageFile(ctx, image).exists()) {
            b.putString(DEV_IMAGE, "");
        }
        return b;
    }

    /**
     * 保存设备外观配置。imageName 为空表示不使用自定义图片，会删除旧文件。
     */
    static void saveDevice(Context ctx, String address, String name,
                           String imageName) {
        String old = prefs(ctx).getString(key(address, "image"), "");
        if (!old.isEmpty() && !old.equals(imageName)) {
            //noinspection ResultOfMethodCallIgnored
            imageFile(ctx, old).delete();
        }
        SharedPreferences.Editor e = prefs(ctx).edit()
                .putString(key(address, "name"), name == null ? "" : name.trim())
                .putString(key(address, "image"), imageName == null ? "" : imageName);
        e.apply();
    }

    static Bundle status(Context ctx) {
        SharedPreferences p = prefs(ctx);
        Bundle b = new Bundle();
        b.putLong("hook_time", p.getLong("hook_time", 0L));
        b.putInt("hook_pid", p.getInt("hook_pid", 0));
        b.putString("hook_info", p.getString("hook_info", ""));
        b.putInt("event_count", p.getInt("event_count", 0));
        b.putString("last_device", p.getString("last_device", ""));
        b.putLong("last_device_time", p.getLong("last_device_time", 0L));
        b.putBoolean("log_enabled", p.getBoolean(KEY_LOG_ENABLED, true));
        b.putBoolean("popup_enabled", p.getBoolean(KEY_POPUP_ENABLED, false));
        b.putInt(KEY_POPUP_STYLE, popupStyle(ctx));
        return b;
    }

    private static String readFile(File file) throws Exception {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private static void writeFile(File file, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }
}

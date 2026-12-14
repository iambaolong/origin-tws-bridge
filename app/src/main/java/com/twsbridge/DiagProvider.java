package com.twsbridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 跨进程通道。蓝牙进程（注入）通过 call() 读写日志、配置，读取自定义图片，
 * 模块应用的界面进程读取展示。
 */
public class DiagProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        Bundle out = new Bundle();
        if (ctx == null) {
            return out;
        }
        try {
            switch (method == null ? "" : method) {
                case "log": {
                    String tag = extras != null ? extras.getString("tag", "?") : "?";
                    String msg = extras != null ? extras.getString("msg", "") : "";
                    DiagStore.log(ctx, tag, msg);
                    break;
                }
                case "getLogs":
                    out.putString("text", DiagStore.readLog(ctx));
                    break;
                case "clear":
                    DiagStore.clearLog(ctx);
                    break;
                case "getConfig":
                    out.putBoolean(DiagStore.KEY_LOG_ENABLED, DiagStore.isLogEnabled(ctx));
                    out.putBoolean(DiagStore.KEY_POPUP_ENABLED, DiagStore.isPopupEnabled(ctx));
                    out.putInt(DiagStore.KEY_POPUP_STYLE, DiagStore.popupStyle(ctx));
                    break;
                case "setConfig":
                    DiagStore.setConfig(ctx,
                            extras == null || extras.getBoolean(DiagStore.KEY_LOG_ENABLED, true),
                            extras != null && extras.getBoolean(DiagStore.KEY_POPUP_ENABLED, false),
                            extras != null ? extras.getInt(DiagStore.KEY_POPUP_STYLE,
                                    DiagStore.popupStyle(ctx)) : DiagStore.popupStyle(ctx));
                    break;
                case "heartbeat":
                    DiagStore.noteHeartbeat(ctx, extras);
                    break;
                case "device":
                    DiagStore.noteDevice(ctx, extras != null ? extras.getString("device", "") : "");
                    break;
                case "getStatus":
                    out.putAll(DiagStore.status(ctx));
                    break;
                case "saveDevices":
                    DiagStore.saveDevices(ctx, extras != null ? extras.getString("devices", "") : "");
                    break;
                case "getDevices":
                    out.putString("devices", DiagStore.readDevices(ctx));
                    break;
                case "getDeviceConfig": {
                    String address = deviceAddress(arg, extras);
                    out.putAll(DiagStore.deviceConfig(ctx, address));
                    break;
                }
                case "saveDevice": {
                    String address = deviceAddress(arg, extras);
                    DiagStore.saveDevice(ctx,
                            address,
                            extras != null ? extras.getString(DiagStore.DEV_NAME, "") : "",
                            extras != null ? extras.getString("image_name", "") : "");
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 设备地址优先取 extras，其次取 call 的 arg（便于命令行/调试调用）。 */
    private static String deviceAddress(String arg, Bundle extras) {
        if (extras != null) {
            String address = extras.getString(DiagStore.DEV_ADDRESS, "");
            if (address != null && !address.isEmpty()) {
                return address;
            }
        }
        return arg == null ? "" : arg;
    }

    /** 供蓝牙进程读取自定义图片：content://io.github.lomglong8888.origintwsbridge.diag/image/&lt;文件名&gt;.img */
    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || !"r".equals(mode)) {
            throw new FileNotFoundException("unsupported: " + mode);
        }
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("[A-Za-z0-9_.-]+\\.img")) {
            throw new FileNotFoundException("bad name: " + name);
        }
        File file = DiagStore.imageFile(ctx, name);
        if (!file.exists()) {
            throw new FileNotFoundException(file.getAbsolutePath());
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}

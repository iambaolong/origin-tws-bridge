package com.twsbridge;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;
import java.util.UUID;

/**
 * 三星 Galaxy Buds 私有 RFCOMM(SPP) 电量读取：连接后耳机主动推送状态帧，
 * 帧内包含左耳、右耳、充电盒电量。
 * 协议参考 ThePBone/GalaxyBuds-BatteryLevel（MIT）与 Gadgetbridge 的公开实现。
 */
final class SamsungBudsLink {

    private static final UUID UUID_SPP =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final UUID UUID_LEGACY =
            UUID.fromString("00001102-0000-1000-8000-00805f9b34fd");

    private static final Object LOCK = new Object();
    private static volatile BluetoothSocket socket;
    private static volatile boolean running;
    private static volatile String currentAddress;
    private static int frameCount;
    private static int lastLeft = -1;
    private static int lastRight = -1;
    private static int lastCase = -1;
    private static int lastPlacement = -1;

    private SamsungBudsLink() {
    }

    static void start(final BluetoothDevice device) {
        if (device == null) {
            return;
        }
        final String address = safeAddress(device);
        if (address == null) {
            return;
        }
        synchronized (LOCK) {
            if (running && address.equals(currentAddress)) {
                return;
            }
            stopLocked();
            running = true;
            currentAddress = address;
            frameCount = 0;
            lastLeft = lastRight = lastCase = -1;
            lastPlacement = -1;
        }
        Thread thread = new Thread(() -> run(device), "twsbridge-spp");
        thread.setDaemon(true);
        thread.start();
    }

    static void stop() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        running = false;
        currentAddress = null;
        BluetoothSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void run(BluetoothDevice device) {
        String address = safeAddress(device);
        BluetoothSocket sock = null;
        try {
            sock = open(device);
            if (sock == null) {
                return;
            }
            synchronized (LOCK) {
                if (!running) {
                    try {
                        sock.close();
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                socket = sock;
            }
            HookEngine.log("spp", "已连接 SPP " + address);

            InputStream in = sock.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            while (running) {
                int n = in.read(chunk);
                if (n < 0) {
                    break;
                }
                buffer.write(chunk, 0, n);
                parse(buffer, address);
            }
            HookEngine.log("spp", "SPP 连接结束 " + address);
        } catch (Throwable t) {
            HookEngine.log("spp", "SPP 读取中断: " + t);
        } finally {
            try {
                if (sock != null) {
                    sock.close();
                }
            } catch (Throwable ignored) {
            }
            synchronized (LOCK) {
                if (socket == sock) {
                    socket = null;
                    running = false;
                    currentAddress = null;
                }
            }
        }
    }

    private static BluetoothSocket open(BluetoothDevice device) {
        try {
            BluetoothSocket s = device.createRfcommSocketToServiceRecord(UUID_SPP);
            s.connect();
            return s;
        } catch (Throwable t) {
            HookEngine.log("spp", "标准 SPP 连接失败: " + t);
        }
        try {
            BluetoothSocket s = device.createRfcommSocketToServiceRecord(UUID_LEGACY);
            s.connect();
            return s;
        } catch (Throwable t) {
            HookEngine.log("spp", "旧版 UUID 连接失败: " + t);
        }
        try {
            BluetoothSocket s = (BluetoothSocket) device.getClass()
                    .getMethod("createRfcommSocket", int.class).invoke(device, 1);
            s.connect();
            return s;
        } catch (Throwable t) {
            HookEngine.log("spp", "RFCOMM channel 1 连接失败: " + t);
        }
        return null;
    }

    /** 从缓冲区里切出完整帧；帧格式：SOM(1) + 长度/类型(2) + 消息ID(1) + payload + CRC(2) + EOM(1)。 */
    private static void parse(ByteArrayOutputStream buffer, String address) {
        byte[] data = buffer.toByteArray();
        int offset = 0;
        while (true) {
            int remaining = data.length - offset;
            if (remaining < 6) {
                break;
            }
            int som = data[offset] & 0xFF;
            if (som != 0xFD && som != 0xFE) {
                offset++;
                continue;
            }
            boolean modern = som == 0xFD;
            int size = data[offset + (modern ? 1 : 2)] & 0xFF;
            if (size > 250) {
                offset++;
                continue;
            }
            int total = size + 4;
            if (remaining < total) {
                break;
            }
            int eom = data[offset + total - 1] & 0xFF;
            if (eom != (modern ? 0xDD : 0xEE)) {
                offset++;
                continue;
            }
            handleFrame(data, offset, total, address);
            offset += total;
        }
        if (offset > 0) {
            buffer.reset();
            if (offset < data.length) {
                buffer.write(data, offset, data.length - offset);
            }
        }
    }

    private static void handleFrame(byte[] data, int offset, int total, String address) {
        frameCount++;
        if (frameCount <= 10) {
            HookEngine.log("spp", "帧 " + hex(data, offset, total));
        }
        int msgId = data[offset + 3] & 0xFF;
        int payload = offset + 4;
        if (msgId != 0x60 && msgId != 0x61) {
            return;
        }
        int left;
        int right;
        int box;
        int placementByte;
        if (msgId == 0x61) {
            if (total < 12) {
                return;
            }
            left = data[payload + 2] & 0xFF;
            right = data[payload + 3] & 0xFF;
            placementByte = data[payload + 6] & 0xFF;
            box = data[payload + 7] & 0xFF;
        } else {
            if (total < 11) {
                return;
            }
            left = data[payload + 1] & 0xFF;
            right = data[payload + 2] & 0xFF;
            placementByte = data[payload + 5] & 0xFF;
            box = data[payload + 6] & 0xFF;
        }
        left = sane(left);
        right = sane(right);
        box = sane(box);
        // 放置状态：高 4 位左耳、低 4 位右耳；3=在盒内，4=合盖在盒内。
        int leftPlace = (placementByte >> 4) & 0xF;
        int rightPlace = placementByte & 0xF;
        boolean inCase = leftPlace >= 3 && leftPlace <= 4 || rightPlace >= 3 && rightPlace <= 4;
        if (left == lastLeft && right == lastRight && box == lastCase
                && placementByte == lastPlacement) {
            return;
        }
        lastLeft = left;
        lastRight = right;
        lastCase = box;
        lastPlacement = placementByte;
        HookEngine.onSppBattery(address, left, right, box, inCase);
    }

    private static int sane(int value) {
        return value >= 0 && value <= 100 ? value : -1;
    }

    private static String safeAddress(BluetoothDevice device) {
        try {
            return device.getAddress();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hex(byte[] data, int offset, int length) {
        StringBuilder sb = new StringBuilder(length * 3);
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format(Locale.US, "%02X", data[offset + i] & 0xFF));
        }
        return sb.toString();
    }
}

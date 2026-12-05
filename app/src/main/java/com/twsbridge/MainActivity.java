package com.twsbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

public class MainActivity extends Activity {

    private static final Uri URI_DIAG = Uri.parse("content://" + DiagStore.AUTHORITY);
    private static final int REQ_PICK_IMAGE = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private TextView logView;
    private CheckBox logSwitch;
    private CheckBox popupSwitch;
    private RadioGroup styleGroup;
    private LinearLayout deviceList;
    private boolean binding;

    // 当前配置弹窗状态
    private String dialogAddress;
    private EditText dialogName;
    private ImageView dialogPreview;
    private File pendingImage;
    private boolean pendingImageRemoved;

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        applySystemBars();
    }

    /** Android 15+ 强制 edge-to-edge，需要自己处理系统栏避让与图标明暗。 */
    private void applySystemBars() {
        Window window = getWindow();
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            boolean night = (getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(night ? 0 : mask, mask);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        refreshDevices();
        handler.removeCallbacks(refreshTask);
        handler.postDelayed(refreshTask, 2000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refreshTask);
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(0, bars.top, 0, bars.bottom);
            return insets;
        });
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Origin TWS Bridge");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(primaryColor());
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("让 iQOO / vivo 在连接任意品牌蓝牙耳机时弹出连接卡片，支持电量显示与逐设备自定义名称、图片。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setTextColor(hintColor());
        hint.setPadding(0, dp(6), 0, dp(16));
        root.addView(hint);

        popupSwitch = checkBox("连接耳机时显示弹窗");
        popupSwitch.setOnCheckedChangeListener((v, checked) -> {
            if (!binding) {
                saveConfig();
            }
        });
        root.addView(popupSwitch, matchWrap());

        logSwitch = checkBox("记录诊断日志");
        logSwitch.setOnCheckedChangeListener((v, checked) -> {
            if (!binding) {
                saveConfig();
            }
        });
        root.addView(logSwitch, matchWrap());

        TextView styleLabel = new TextView(this);
        styleLabel.setText("弹窗样式");
        styleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        styleLabel.setTextColor(hintColor());
        styleLabel.setPadding(0, dp(10), 0, 0);
        root.addView(styleLabel);

        styleGroup = new RadioGroup(this);
        styleGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton radioTop = new RadioButton(this);
        radioTop.setId(1);
        radioTop.setText("顶部小卡片");
        radioTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        radioTop.setTextColor(primaryColor());
        styleGroup.addView(radioTop);
        RadioButton radioBottom = new RadioButton(this);
        radioBottom.setId(2);
        radioBottom.setText("底部大弹窗");
        radioBottom.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        radioBottom.setTextColor(primaryColor());
        styleGroup.addView(radioBottom);
        RadioButton radioAuto = new RadioButton(this);
        radioAuto.setId(3);
        radioAuto.setText("自动模式");
        radioAuto.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        radioAuto.setTextColor(primaryColor());
        styleGroup.addView(radioAuto);
        styleGroup.setOnCheckedChangeListener((group, checkedId) -> {
            if (!binding) {
                saveConfig();
            }
        });
        root.addView(styleGroup, matchWrap());

        // 已配对设备
        LinearLayout deviceHeader = new LinearLayout(this);
        deviceHeader.setOrientation(LinearLayout.HORIZONTAL);
        deviceHeader.setGravity(android.view.Gravity.CENTER_VERTICAL);
        deviceHeader.setPadding(0, dp(18), 0, dp(6));
        TextView deviceTitle = sectionTitle("耳机设置");
        deviceHeader.addView(deviceTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        deviceHeader.addView(button("刷新", v -> refreshDevices()), wrapWrap());
        root.addView(deviceHeader, matchWrap());

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        root.addView(deviceList, matchWrap());

        // 状态
        TextView statusTitle = sectionTitle("模块状态");
        statusTitle.setPadding(0, dp(20), 0, dp(8));
        root.addView(statusTitle);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setTextColor(primaryColor());
        statusView.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusView.setBackground(cardBackground());
        statusView.setTextIsSelectable(true);
        root.addView(statusView, matchWrap());

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(10), 0, dp(16));
        buttons.addView(button("刷新", v -> refresh()), weightWrap());
        buttons.addView(button("清空", v -> {
            call("clear", null);
            refresh();
        }), weightWrap());
        buttons.addView(button("复制", v -> copyLog()), weightWrap());
        buttons.addView(button("分享", v -> shareLog()), weightWrap());
        root.addView(buttons, matchWrap());

        logView = new TextView(this);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(primaryColor());
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(12), dp(12), dp(12), dp(12));
        logView.setBackground(cardBackground());
        logView.setText("暂无日志");
        root.addView(logView, matchWrap());

        TextView footer = new TextView(this);
        footer.setText("在 LSPosed 中启用模块并勾选 com.android.bluetooth 后，重启蓝牙即可生效。\n配对设备列表由蓝牙进程同步，若为空请开关一次蓝牙。");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footer.setTextColor(hintColor());
        footer.setPadding(0, dp(16), 0, 0);
        root.addView(footer);

        return scroll;
    }

    // ---------- 设备列表 ----------

    private void refreshDevices() {
        if (deviceList == null) {
            return;
        }
        deviceList.removeAllViews();
        Bundle b = call("getDevices", null);
        String raw = b.getString("devices", "");
        if (TextUtils.isEmpty(raw)) {
            TextView empty = new TextView(this);
            empty.setText("尚未获取到已配对设备。开关一次蓝牙后会自动同步。");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTextColor(hintColor());
            empty.setPadding(dp(4), dp(4), dp(4), dp(12));
            deviceList.addView(empty, matchWrap());
            return;
        }
        for (String line : raw.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t", 2);
            String address = parts[0].trim();
            if (address.isEmpty()) {
                continue;
            }
            String name = parts.length > 1 ? parts[1].trim() : "";
            if (name.isEmpty() || "?".equals(name)) {
                name = address;
            }
            deviceList.addView(deviceRow(address, name));
        }
    }

    private View deviceRow(String address, String name) {
        Bundle arg = new Bundle();
        arg.putString(DiagStore.DEV_ADDRESS, address);
        Bundle cfg = call("getDeviceConfig", arg);
        boolean custom = !TextUtils.isEmpty(cfg.getString(DiagStore.DEV_NAME, ""))
                || !TextUtils.isEmpty(cfg.getString(DiagStore.DEV_IMAGE, ""));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(getColor(R.color.card_bg));
        bg.setCornerRadius(dp(14));
        row.setBackground(bg);
        LinearLayout.LayoutParams rowParams = matchWrap();
        rowParams.bottomMargin = dp(8);
        row.setLayoutParams(rowParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView nameView = new TextView(this);
        String display = TextUtils.isEmpty(cfg.getString(DiagStore.DEV_NAME, ""))
                ? name : cfg.getString(DiagStore.DEV_NAME, "");
        nameView.setText(display);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nameView.setTypeface(Typeface.DEFAULT_BOLD);
        nameView.setTextColor(primaryColor());
        texts.addView(nameView);

        TextView addrView = new TextView(this);
        addrView.setText(address + (custom ? " · 已自定义" : " · 点击配置"));
        addrView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        addrView.setTextColor(hintColor());
        texts.addView(addrView);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> showDeviceDialog(address, name));
        return row;
    }

    // ---------- 单设备配置 ----------

    private void showDeviceDialog(String address, String fallbackName) {
        dialogAddress = address;
        pendingImage = null;
        pendingImageRemoved = false;

        Bundle arg = new Bundle();
        arg.putString(DiagStore.DEV_ADDRESS, address);
        Bundle cfg = call("getDeviceConfig", arg);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        TextView nameLabel = new TextView(this);
        nameLabel.setText("显示名称");
        nameLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        nameLabel.setTextColor(hintColor());
        box.addView(nameLabel);

        dialogName = new EditText(this);
        dialogName.setHint(fallbackName);
        dialogName.setText(cfg.getString(DiagStore.DEV_NAME, ""));
        dialogName.setSingleLine(true);
        dialogName.setInputType(InputType.TYPE_CLASS_TEXT);
        dialogName.setTextColor(primaryColor());
        dialogName.setHintTextColor(hintColor());
        box.addView(dialogName, matchWrap());

        TextView imageLabel = new TextView(this);
        imageLabel.setText("自定义图片（耳机照片或图标）");
        imageLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        imageLabel.setTextColor(hintColor());
        imageLabel.setPadding(0, dp(14), 0, dp(6));
        box.addView(imageLabel);

        LinearLayout imageRow = new LinearLayout(this);
        imageRow.setOrientation(LinearLayout.HORIZONTAL);
        imageRow.setGravity(android.view.Gravity.CENTER_VERTICAL);

        dialogPreview = new ImageView(this);
        dialogPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        dialogPreview.setClipToOutline(true);
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(0x00000000);
        frame.setCornerRadius(dp(14));
        dialogPreview.setBackground(frame);
        imageRow.addView(dialogPreview, new LinearLayout.LayoutParams(dp(56), dp(56)));

        LinearLayout imageButtons = new LinearLayout(this);
        imageButtons.setOrientation(LinearLayout.VERTICAL);
        imageButtons.setPadding(dp(14), 0, 0, 0);
        imageButtons.addView(button("选择图片", v -> pickImage()), wrapWrap());
        imageButtons.addView(button("移除图片", v -> {
            pendingImage = null;
            pendingImageRemoved = true;
            dialogPreview.setImageDrawable(null);
        }), wrapWrap());
        imageRow.addView(imageButtons, wrapWrap());
        box.addView(imageRow, matchWrap());

        showExistingImage(address);

        new AlertDialog.Builder(this)
                .setTitle(fallbackName + " 的弹窗设置")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> saveDeviceDialog(fallbackName))
                .setNeutralButton("预览", (d, w) -> {
                    saveDeviceDialog(fallbackName);
                    requestPreview(address, fallbackName);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showExistingImage(String address) {
        File file = DiagStore.imageFile(this, DiagStore.imageName(address));
        Bitmap bitmap = file.exists() ? decodeImage(file, dp(96)) : null;
        dialogPreview.setImageBitmap(bitmap);
    }

    private void saveDeviceDialog(String fallbackName) {
        String address = dialogAddress;
        if (address == null) {
            return;
        }
        String imageName = "";
        File target = DiagStore.imageFile(this, DiagStore.imageName(address));
        if (pendingImage != null) {
            try (InputStream in = new java.io.FileInputStream(pendingImage);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                imageName = DiagStore.imageName(address);
            } catch (Throwable t) {
                Toast.makeText(this, "图片保存失败: " + t, Toast.LENGTH_SHORT).show();
            }
        } else if (!pendingImageRemoved && target.exists()) {
            imageName = DiagStore.imageName(address);
        }
        Bundle b = new Bundle();
        b.putString(DiagStore.DEV_ADDRESS, address);
        b.putString(DiagStore.DEV_NAME, dialogName != null ? dialogName.getText().toString() : "");
        b.putString("image_name", imageName);
        call("saveDevice", b);
        Intent refresh = new Intent("com.twsbridge.action.REFRESH");
        refresh.setPackage("com.android.bluetooth");
        sendBroadcast(refresh);
        dialogAddress = null;
        pendingImage = null;
        pendingImageRemoved = false;
        refreshDevices();
    }

    private void pickImage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        startActivityForResult(intent, REQ_PICK_IMAGE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_IMAGE || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        File cache = new File(getCacheDir(), "pending_image");
        try (InputStream in = getContentResolver().openInputStream(data.getData());
             OutputStream out = new FileOutputStream(cache)) {
            if (in == null) {
                throw new IllegalStateException("无法读取图片");
            }
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            pendingImage = cache;
            pendingImageRemoved = false;
            dialogPreview.setImageBitmap(decodeImage(cache, dp(96)));
        } catch (Throwable t) {
            Toast.makeText(this, "读取图片失败: " + t, Toast.LENGTH_SHORT).show();
        }
    }

    private Bitmap decodeImage(File file, int targetPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0) {
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= targetPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        } catch (Throwable t) {
            return null;
        }
    }

    private void requestPreview(String address, String name) {
        Intent intent = new Intent("com.twsbridge.action.PREVIEW");
        intent.setPackage("com.android.bluetooth");
        intent.putExtra("address", address);
        intent.putExtra("name", name);
        sendBroadcast(intent);
        Toast.makeText(this, "已发送预览请求", Toast.LENGTH_SHORT).show();
    }

    // ---------- 状态与日志 ----------

    private void refresh() {
        refreshStatus();
        Bundle logs = call("getLogs", null);
        String text = logs.getString("text", "");
        String display = text.isEmpty() ? "暂无日志" : text;
        if (!TextUtils.equals(logView.getText(), display)) {
            logView.setText(display);
        }
    }

    private void refreshStatus() {
        Bundle config = call("getConfig", null);
        binding = true;
        logSwitch.setChecked(config.getBoolean(DiagStore.KEY_LOG_ENABLED, true));
        popupSwitch.setChecked(config.getBoolean(DiagStore.KEY_POPUP_ENABLED, false));
        int style = config.getInt(DiagStore.KEY_POPUP_STYLE, DiagStore.STYLE_TOP);
        styleGroup.check(style == DiagStore.STYLE_BOTTOM ? 2
                : style == DiagStore.STYLE_AUTO ? 3 : 1);
        binding = false;

        String status = buildStatus(call("getStatus", null));
        if (!TextUtils.equals(statusView.getText(), status)) {
            statusView.setText(status);
        }
    }

    private String buildStatus(Bundle st) {
        long hookTime = st.getLong("hook_time", 0L);
        StringBuilder sb = new StringBuilder();
        if (hookTime <= 0) {
            sb.append("钩子状态：尚未收到心跳\n\n")
                    .append("请确认：\n")
                    .append("1. 已在 LSPosed 中启用本模块\n")
                    .append("2. 作用域勾选 com.android.bluetooth\n")
                    .append("3. 重启手机或开关一次蓝牙");
            return sb.toString();
        }
        sb.append("钩子状态：已注入蓝牙进程\n")
                .append("PID：").append(st.getInt("hook_pid", 0)).append('\n')
                .append("最近心跳：").append(formatTime(hookTime)).append('\n')
                .append("事件数：").append(st.getInt("event_count", 0));
        String info = st.getString("hook_info", "");
        if (info != null && !info.isEmpty()) {
            sb.append('\n').append(info);
        }
        String last = st.getString("last_device", "");
        if (last != null && !last.isEmpty()) {
            sb.append("\n最近设备：").append(last);
        }
        return sb.toString();
    }

    private void saveConfig() {
        Bundle b = new Bundle();
        b.putBoolean(DiagStore.KEY_LOG_ENABLED, logSwitch.isChecked());
        b.putBoolean(DiagStore.KEY_POPUP_ENABLED, popupSwitch.isChecked());
        int checked = styleGroup.getCheckedRadioButtonId();
        b.putInt(DiagStore.KEY_POPUP_STYLE,
                checked == 2 ? DiagStore.STYLE_BOTTOM
                        : checked == 3 ? DiagStore.STYLE_AUTO : DiagStore.STYLE_TOP);
        call("setConfig", b);
    }

    private Bundle call(String method, Bundle extras) {
        try {
            Bundle b = getContentResolver().call(URI_DIAG, method, null, extras);
            return b != null ? b : new Bundle();
        } catch (Throwable t) {
            Bundle b = new Bundle();
            b.putString("text", "通道不可用: " + t);
            return b;
        }
    }

    private void copyLog() {
        String text = logView.getText().toString();
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("TWS Bridge log", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareLog() {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, "TWS Bridge 日志");
        intent.putExtra(Intent.EXTRA_TEXT, logView.getText().toString());
        startActivity(Intent.createChooser(intent, "分享日志"));
    }

    // ---------- 控件工具 ----------

    private TextView sectionTitle(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(primaryColor());
        return view;
    }

    private CheckBox checkBox(String text) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.setTextColor(primaryColor());
        return box;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(primaryColor());
        b.setAllCaps(false);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout.LayoutParams weightWrap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private GradientDrawable cardBackground() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(getColor(R.color.card_bg));
        d.setCornerRadius(dp(14));
        return d;
    }

    private int primaryColor() {
        return getColor(R.color.text_primary);
    }

    private int hintColor() {
        return getColor(R.color.text_hint);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String formatTime(long time) {
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US);
        return fmt.format(new java.util.Date(time));
    }
}

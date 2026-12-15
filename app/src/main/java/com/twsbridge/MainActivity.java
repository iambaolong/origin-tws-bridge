package com.twsbridge;

import static androidx.appcompat.R.attr.colorPrimary;
import static com.google.android.material.R.attr.*;
import static com.google.android.material.R.style.*;

import android.transition.ChangeBounds;
import android.transition.Fade;
import android.transition.TransitionManager;
import android.transition.TransitionSet;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.view.animation.PathInterpolator;
import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.ColorUtils;
import android.view.Gravity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.MenuItem;
import android.view.View;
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

public class MainActivity extends BridgeActivity {

    private static final Uri URI_DIAG = Uri.parse("content://" + DiagStore.AUTHORITY);
    private static final int REQ_PICK_IMAGE = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView statusView;
    private MaterialSwitch popupSwitch;
    private RadioGroup styleGroup;
    private TextView statusTitle;
    private String dialogFallback;
    private MaterialButton removeImage;
    private LinearLayout deviceList;
    private LinearLayout panes;
    private LinearLayout statusContent;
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
        getWindow().setDecorFitsSystemWindows(false);
        setContentView(buildUi());
        if (savedInstanceState != null && savedInstanceState.containsKey("address")) {
            restoreDialog(savedInstanceState);
        }
        applySystemBars();
    }

    /** Android 15+ 强制 edge-to-edge，需要自己处理系统栏避让与图标明暗。 */
    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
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
        int overlap = getResources().getDimensionPixelSize(R.dimen.bridge_toolbar_corner);
        MaterialToolbar homeBar = new MaterialToolbar(this);
        homeBar.setTitle(R.string.app_name);
        MenuItem logAction = homeBar.getMenu().add(R.string.diagnostic_logs);
        logAction.setIcon(R.drawable.ic_logs);
        logAction.setIconTintList(ColorStateList.valueOf(tone(colorOnPrimaryContainer)));
        logAction.setContentDescription(getString(R.string.diagnostic_logs));
        logAction.setTooltipText(getString(R.string.diagnostic_logs));
        logAction.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        logAction.setOnMenuItemClickListener(item -> {
            startActivity(new Intent(this, LogsActivity.class));
            return true;
        });

        ScrollView settingsPage = newPage(R.id.settings_scroll);
        settingsPage.addView(buildSettings(overlap), matchWrap());
        return screenWithToolbar(homeBar, settingsPage, overlap, 1040);
    }

    private ScrollView newPage(int id) {
        ScrollView page = new ScrollView(this);
        page.setVerticalScrollBarEnabled(false);
        page.setId(id);
        page.setFillViewport(true);
        // 允许内容滚过导航栏区域，滚动到底时由底部内边距避让系统按钮。
        page.setClipToPadding(false);
        page.setBackgroundColor(tone(colorSurface));
        return page;
    }

    private View buildSettings(int overlap) {
        LinearLayout root = column();
        root.setPadding(0, overlap + dp(16), 0, dp(32));
        panes = column();
        root.addView(panes, matchWrap());
        LinearLayout settings = column();
        LinearLayout diagnostics = column();
        if (getResources().getConfiguration().screenWidthDp >= 600) {
            panes.setOrientation(LinearLayout.HORIZONTAL);
            panes.setBaselineAligned(false);
            panes.addView(settings, weighted());
            LinearLayout.LayoutParams side = weighted();
            side.setMarginStart(dp(16));
            panes.addView(diagnostics, side);
        } else {
            panes.addView(settings, matchWrap());
            panes.addView(diagnostics, matchWrap());
        }

        popupSwitch = new MaterialSwitch(this);
        LinearLayout hero = panel(settings);
        hero.setPadding(dp(16), dp(8), dp(16), dp(16));
        hero.addView(switchRow("连接时显示弹窗", R.drawable.ic_popup, popupSwitch), matchWrap());
        styleGroup = (RadioGroup) getLayoutInflater()
                .inflate(R.layout.popup_styles, hero, false);
        hero.addView(styleGroup);
        initSegments();
        TextView hint = body("");
        hint.setPadding(0, dp(12), 0, dp(4));
        hero.addView(hint, matchWrap());
        styleGroup.setOnCheckedChangeListener((group, id) -> {
            setCardText(hint, id == R.id.auto_card ? "在桌面显示底部大图，在应用内显示顶部卡片。"
                    : id == R.id.bottom_card ? "在屏幕底部显示耳机图片、名称和电量。"
                    : "在屏幕顶部显示耳机名称和电量。");
            if (!binding) saveConfig();
        });
        popupSwitch.setOnCheckedChangeListener((v, enabled) -> {
            if (!binding) saveConfig();
        });

        section(settings, "已配对设备", R.drawable.ic_headphones, v -> refreshDevices());
        deviceList = column();
        settings.addView(deviceList, matchWrap());
        section(diagnostics, "模块状态", R.drawable.ic_activity, v -> refreshStatus());
        statusContent = panel(diagnostics);
        statusTitle = label("", TextAppearance_Material3_TitleMedium, colorPrimary);
        statusContent.addView(statusTitle);
        statusView = body("");
        statusView.setPadding(0, dp(8), 0, 0);
        statusView.setTextIsSelectable(true);
        statusContent.addView(statusView, matchWrap());

        return root;
    }

    private void initSegments() {
        boolean rtl = getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int last = styleGroup.getChildCount() - 1;
        ColorStateList ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(tone(colorOnSurface), 31));
        int idle = tone(colorSurfaceContainer);
        int active = tone(colorSecondaryContainer);
        int idleText = tone(colorOnSurface);
        int activeText = tone(colorOnSecondaryContainer);
        for (int i = 0; i <= last; i++) {
            RadioButton segment = (RadioButton) styleGroup.getChildAt(i);
            boolean leftEnd = i == (rtl ? last : 0);
            boolean rightEnd = i == (rtl ? 0 : last);
            GradientDrawable shape = new GradientDrawable();
            segment.setBackground(new RippleDrawable(ripple, shape, null));
            ValueAnimator motion = ValueAnimator.ofFloat(0f, 1f);
            motion.setDuration(260);
            motion.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
            motion.addUpdateListener(animator -> {
                float progress = (float) animator.getAnimatedValue();
                float outer = segment.getHeight() / 2f;
                float inner = dp(10) + (outer - dp(10)) * progress;
                float left = leftEnd ? outer : inner;
                float right = rightEnd ? outer : inner;
                shape.setCornerRadii(new float[]{left, left, right, right, right, right, left, left});
                shape.setColor(ColorUtils.blendARGB(idle, active, progress));
                segment.setTextColor(ColorUtils.blendARGB(idleText, activeText, progress));
            });
            segment.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                if (b - t != oldB - oldT) {
                    motion.cancel();
                    motion.setFloatValues(0f, 1f);
                    motion.setCurrentFraction(segment.isChecked() ? 1f : 0f);
                }
            });
            segment.setOnCheckedChangeListener((button, checked) -> {
                segment.setTypeface(Typeface.DEFAULT, checked ? Typeface.BOLD : Typeface.NORMAL);
                if (!segment.isLaidOut()) return;
                float current = (float) motion.getAnimatedValue();
                motion.cancel();
                motion.setFloatValues(current, checked ? 1f : 0f);
                motion.start();
            });
        }
    }

    // ---------- 设备列表 ----------

    private void refreshDevices() {
        if (deviceList == null) {
            return;
        }
        Bundle b = call("getDevices", null);
        String raw = b.getString("devices", "");
        // 按地址匹配刷新前后的卡片，让后续设备和模块状态一起移动。
        if (panes.isLaidOut() && panes.isShown()) {
            TransitionSet motion = new TransitionSet();
            motion.addTransition(new ChangeBounds());
            motion.addTransition(new Fade().addTarget(MaterialCardView.class));
            motion.setDuration(260);
            motion.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
            TransitionManager.beginDelayedTransition(panes, motion);
        }
        deviceList.removeAllViews();
        if (TextUtils.isEmpty(raw)) {
            panel(deviceList).addView(body("还没有同步到设备。请关闭再打开蓝牙，然后点刷新。"));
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

        MaterialCardView card = (MaterialCardView) getLayoutInflater()
                .inflate(R.layout.card, deviceList, false);
        LinearLayout.LayoutParams params = matchWrap();
        params.bottomMargin = dp(8);
        card.setLayoutParams(params);
        card.setTransitionName("device-" + address);
        LinearLayout line = row();
        line.setPadding(dp(16), dp(16), dp(16), dp(16));
        ImageView avatar = icon(R.drawable.ic_headphones);
        avatar.setBackground(rounded(colorPrimaryContainer, 20));
        avatar.setImageTintList(ColorStateList.valueOf(tone(colorOnPrimaryContainer)));
        avatar.setPadding(dp(8), dp(8), dp(8), dp(8));
        line.addView(avatar, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout details = column();
        details.setPadding(dp(12), 0, dp(8), 0);
        String alias = cfg.getString(DiagStore.DEV_NAME, "");
        String display = TextUtils.isEmpty(alias) ? name : alias;
        details.addView(label(display, TextAppearance_Material3_TitleMedium, colorOnSurface));
        details.addView(body(address));
        details.addView(body(custom ? "已自定义 · 点击编辑" : "点击编辑"));
        line.addView(details, weighted());
        MaterialSwitch devicePopup = new MaterialSwitch(this);
        devicePopup.setContentDescription(getString(R.string.device_popup_toggle, display));
        devicePopup.setMinHeight(dp(48));
        devicePopup.setMinWidth(dp(48));
        devicePopup.setChecked(cfg.getBoolean(DiagStore.DEV_POPUP_ENABLED, false));
        devicePopup.setOnCheckedChangeListener((v, checked) ->
                DiagStore.setDevicePopupEnabled(this, address, checked));
        line.addView(devicePopup);
        card.addView(line, matchWrap());
        card.setOnClickListener(v -> showDeviceDialog(address, name));
        card.setFocusable(true);
        return card;
    }

    private void showDeviceDialog(String address, String fallbackName) {
        dialogAddress = address;
        dialogFallback = fallbackName;
        pendingImage = null;
        pendingImageRemoved = false;
        Bundle arg = new Bundle();
        arg.putString(DiagStore.DEV_ADDRESS, address);
        Bundle cfg = call("getDeviceConfig", arg);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout box = column();
        box.setPadding(dp(24), dp(24), dp(24), dp(16));
        TextView heading = label("耳机弹窗设置", TextAppearance_Material3_HeadlineSmall, colorOnSurface);
        heading.setGravity(Gravity.CENTER);
        heading.setAccessibilityHeading(true);
        heading.setPadding(0, 0, 0, dp(16));
        box.addView(heading, matchWrap());
        scroll.addView(box, matchWrap());
        TextInputLayout field = new TextInputLayout(this);
        field.setHint("显示名称");
        dialogName = new TextInputEditText(field.getContext());
        dialogName.setInputType(InputType.TYPE_CLASS_TEXT);
        dialogName.setSingleLine(true);
        dialogName.setText(cfg.getString(DiagStore.DEV_NAME, ""));
        field.addView(dialogName, matchWrap());
        box.addView(field, matchWrap());
        TextView helper = label("留空使用 " + fallbackName,
                TextAppearance_Material3_BodySmall, colorOnSurfaceVariant);
        helper.setSingleLine(true);
        helper.setEllipsize(TextUtils.TruncateAt.END);
        helper.setGravity(Gravity.CENTER);
        helper.setPadding(0, dp(6), 0, 0);
        box.addView(helper, matchWrap());

        TextView title = label("底部弹窗图片", TextAppearance_Material3_TitleSmall, colorOnSurface);
        title.setPadding(0, dp(20), 0, dp(8));
        box.addView(title);
        LinearLayout images = row();
        dialogPreview = new ImageView(this);
        dialogPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        dialogPreview.setClipToOutline(true);
        dialogPreview.setBackground(rounded(colorSurfaceContainerHighest, 16));
        images.addView(dialogPreview, new LinearLayout.LayoutParams(dp(80), dp(80)));
        LinearLayout controls = column();
        controls.setPadding(dp(12), 0, 0, 0);
        controls.addView(button("选择图片", v -> pickImage()));
        removeImage = button("移除图片", v -> {
            pendingImage = null;
            pendingImageRemoved = true;
            showImage(null);
        });
        controls.addView(removeImage);
        images.addView(controls, weighted());
        box.addView(images, matchWrap());
        File file = DiagStore.imageFile(this, DiagStore.imageName(address));
        showImage(file.exists() ? decodeImage(file, dp(96)) : null);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setView(scroll)
                .setOnDismissListener(d -> dialogAddress = null)
                .create();
        BackMotion motion = new BackMotion(dialog);
        LinearLayout actions = row();
        actions.setPadding(0, dp(16), 0, 0);
        MaterialButton save = new MaterialButton(this);
        save.setText("保存");
        save.setMinWidth(0);
        save.setMinHeight(dp(48));
        save.setPaddingRelative(dp(4), 0, dp(4), 0);
        save.setOnClickListener(v -> {
            motion.close(() -> {
                saveDeviceDialog();
                dialog.dismiss();
            });
        });
        MaterialButton cancel = button("取消", v -> motion.close(dialog::cancel));
        MaterialButton preview = button("预览", v -> {
            String draft = dialogName.getText().toString().trim();
            File source = pendingImage != null ? pendingImage : file;
            Bitmap icon = pendingImageRemoved || !source.exists()
                    ? null : decodeImage(source, PopupView.iconSize(this));
            PopupView.preview(dialog, draft.isEmpty() ? fallbackName : draft, icon,
                    PopupView.isSamsungBuds(fallbackName));
        });
        preview.setTooltipText("同时预览顶部和底部弹窗，不保存");
        actions.addView(save, weighted());
        actions.addView(cancel, weighted());
        actions.addView(preview, weighted());
        box.addView(actions, matchWrap());
        motion.show();
    }

    private void showImage(Bitmap bitmap) {
        removeImage.setEnabled(bitmap != null);
        dialogPreview.setContentDescription(bitmap == null ? "未设置图片" : "弹窗图片预览");
        if (bitmap == null) {
            dialogPreview.setImageResource(R.drawable.ic_headphones);
            dialogPreview.setImageTintList(ColorStateList.valueOf(tone(colorOnSurfaceVariant)));
            dialogPreview.setPadding(dp(24), dp(24), dp(24), dp(24));
        } else {
            dialogPreview.setImageTintList(null);
            dialogPreview.setPadding(0, 0, 0, 0);
            dialogPreview.setImageBitmap(bitmap);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (dialogAddress != null) {
            out.putString("address", dialogAddress);
            out.putString("fallback", dialogFallback);
            out.putString("name", dialogName.getText().toString());
            out.putBoolean("removed", pendingImageRemoved);
            out.putBoolean("picked", pendingImage != null);
        }
    }

    private void restoreDialog(Bundle state) {
        showDeviceDialog(state.getString("address"), state.getString("fallback"));
        dialogName.setText(state.getString("name"));
        if (state.getBoolean("removed")) {
            removeImage.performClick();
        } else if (state.getBoolean("picked")) {
            File cache = new File(getCacheDir(), "pending_image");
            Bitmap bitmap = decodeImage(cache, dp(96));
            if (bitmap != null) {
                pendingImage = cache;
                showImage(bitmap);
            }
        }
    }

    private void saveDeviceDialog() {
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
        if (dialogAddress == null || requestCode != REQ_PICK_IMAGE || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        File cache = new File(getCacheDir(), "incoming_image");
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
            Bitmap bitmap = decodeImage(cache, dp(96));
            if (bitmap == null) throw new IllegalArgumentException("无法解析图片");
            File selected = new File(getCacheDir(), "pending_image");
            if (!cache.renameTo(selected)) throw new java.io.IOException("无法缓存图片");
            pendingImage = selected;
            pendingImageRemoved = false;
            showImage(bitmap);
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

    // ---------- 状态与日志 ----------

    private void refreshStatus() {
        Bundle config = call("getConfig", null);
        binding = true;
        popupSwitch.setChecked(config.getBoolean(DiagStore.KEY_POPUP_ENABLED, false));
        int style = config.getInt(DiagStore.KEY_POPUP_STYLE, DiagStore.STYLE_TOP);
        int id = style == DiagStore.STYLE_BOTTOM ? R.id.bottom_card
                : style == DiagStore.STYLE_AUTO ? R.id.auto_card : R.id.top_card;
        if (styleGroup.getCheckedRadioButtonId() != id) styleGroup.check(id);
        binding = false;

        Bundle state = call("getStatus", null);
        String heading = state.getLong("hook_time", 0L) > 0 ? "已注入蓝牙进程" : "等待模块心跳";
        String status = buildStatus(state);
        if (TextUtils.equals(statusTitle.getText(), heading)
                && TextUtils.equals(statusView.getText(), status)) return;
        statusTitle.setText(heading);
        statusView.setText(status);
        animateHeight(statusContent);
    }

    private String buildStatus(Bundle st) {
        long hookTime = st.getLong("hook_time", 0L);
        StringBuilder sb = new StringBuilder();
        if (hookTime <= 0) {
            return "在 LSPosed 中启用此模块，勾选蓝牙作用域（com.android.bluetooth），然后重新开启蓝牙或重启手机。";
        }
        sb.append("PID：").append(st.getInt("hook_pid", 0)).append('\n')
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
        b.putBoolean(DiagStore.KEY_LOG_ENABLED, DiagStore.isLogEnabled(this));
        b.putBoolean(DiagStore.KEY_POPUP_ENABLED, popupSwitch.isChecked());
        int checked = styleGroup.getCheckedRadioButtonId();
        b.putInt(DiagStore.KEY_POPUP_STYLE,
                checked == R.id.bottom_card ? DiagStore.STYLE_BOTTOM
                        : checked == R.id.auto_card ? DiagStore.STYLE_AUTO : DiagStore.STYLE_TOP);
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

    // ---------- 控件工具 ----------

    private void setCardText(TextView view, String text) {
        if (TextUtils.equals(view.getText(), text)) return;
        view.setText(text);
        animateHeight(view);
    }

    private void animateHeight(View view) {
        int start = view.getHeight();
        if (view.getTag() instanceof ValueAnimator) {
            ((ValueAnimator) view.getTag()).cancel();
        }
        if (!view.isLaidOut() || !view.isShown() || view.getWidth() == 0) return;

        // 按当前可用宽度测量换行后的自然高度。快速切换时从屏幕上的高度接续。
        view.measure(View.MeasureSpec.makeMeasureSpec(view.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int target = view.getMeasuredHeight();
        if (target == start) return;

        ValueAnimator resize = ValueAnimator.ofInt(start, target);
        resize.setDuration(260);
        resize.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        resize.addUpdateListener(animation -> {
            view.getLayoutParams().height = (int) animation.getAnimatedValue();
            view.requestLayout();
        });
        resize.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                view.setTag(null);
                view.getLayoutParams().height = LinearLayout.LayoutParams.WRAP_CONTENT;
                view.requestLayout();
            }
        });
        view.setTag(resize);
        resize.start();
    }

    private TextView body(String text) {
        return label(text, TextAppearance_Material3_BodyMedium, colorOnSurfaceVariant);
    }

    private LinearLayout panel(LinearLayout parent) {
        MaterialCardView card = (MaterialCardView) getLayoutInflater().inflate(R.layout.card, parent, false);
        LinearLayout content = column();
        content.setPadding(dp(16), dp(12), dp(16), dp(16));
        card.addView(content, matchWrap());
        parent.addView(card);
        return content;
    }

    private void section(LinearLayout parent, String title, int glyph, View.OnClickListener refresh) {
        LinearLayout header = row();
        header.setPadding(dp(4), dp(16), 0, dp(4));
        header.addView(icon(glyph));
        TextView heading = label(title, TextAppearance_Material3_TitleMedium, colorOnSurface);
        heading.setAccessibilityHeading(true);
        heading.setPadding(dp(12), 0, 0, 0);
        header.addView(heading, weighted());
        MaterialButton action = button("刷新", refresh);
        action.setIconResource(R.drawable.ic_refresh);
        action.setContentDescription("刷新" + title);
        header.addView(action);
        parent.addView(header, matchWrap());
    }

    private static String formatTime(long time) {
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US);
        return fmt.format(new java.util.Date(time));
    }
}

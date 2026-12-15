package com.twsbridge;

import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextUtils;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 连接弹窗：由蓝牙进程直接添加系统级悬浮窗。
 * 支持两种样式（顶部小卡片 / 底部大弹窗），并按设备应用名称与自定义图片；
 * 电量在收到广播后动态刷新。
 */
final class PopupView {

    private static final long AUTO_DISMISS_MS = 5000L;
    /** 拖动超过卡片尺寸该比例后松手即飞出关闭。 */
    private static final float SWIPE_DISMISS_FRACTION = 0.35f;
    private static final float FLING_VELOCITY_PX_PER_S = 1200f;
    private static final int BOTTOM_CARD_GAP_DP = 16;

    private static float downRawY;
    /** 按下时窗口的 y，拖动以它为基准，避免打断动画后位置跳变。 */
    private static int dragStartY;
    private static float dragStartTranslationY;
    private static VelocityTracker velocityTracker;

    /**
     * 弹窗专用渲染线程。真实连接瞬间蓝牙进程主线程被 A2DP 状态机、音频路由、
     * 广播风暴占满，动画挤在主线程会掉帧；独立 Looper 线程的 Choreographer
     * 不受主线程拥堵影响，动画保持流畅。
     */
    private static HandlerThread popupThread;
    private static Handler popupHandler;

    private static WindowManager windowManager;
    private static View currentView;
    private static View currentWindow;
    private static WindowManager.LayoutParams currentParams;
    /** 窗口静止时的 y 偏移（相对 gravity）。 */
    private static int baseY;
    /** 顶部卡片不能越过状态栏，该值为允许的最小窗口 y。 */
    private static int topYLimit;
    private static ValueAnimator windowAnimator;
    private static Runnable dismissTask;
    private static boolean dismissing;
    private static TextView batteryView;
    private static ImageView batteryIconView;
    private static String currentAddress;
    private static long currentRequestTime;
    private static int singleBatterySizeSp;
    private static boolean multiBatteryShown;
    private static boolean bottomStyle;
    /** 已解码的弹窗图片，避免每次弹窗都在主线程重新解码。 */
    private static final Map<String, Bitmap> ICON_CACHE = new HashMap<>();

    private PopupView() {
    }

    private static Handler popup() {
        synchronized (PopupView.class) {
            if (popupHandler == null) {
                popupThread = new HandlerThread("twsbridge-popup");
                popupThread.start();
                popupHandler = new Handler(popupThread.getLooper());
            }
            return popupHandler;
        }
    }

    static void show(Context context, String address, String fallbackName, int battery,
                     Bundle cfg, long requestedAt) {
        if (context == null) {
            return;
        }
        // 图片解码可能耗时，放在调用线程（后台 IO）完成，避免拖慢弹窗首帧。
        int configured = cfg != null
                ? cfg.getInt(DiagStore.KEY_POPUP_STYLE, DiagStore.STYLE_TOP)
                : DiagStore.STYLE_TOP;
        int style = resolveStyle(context, configured);
        if (configured == DiagStore.STYLE_AUTO) {
            HookEngine.log("popup", "自动模式 -> "
                    + (style == DiagStore.STYLE_BOTTOM ? "底部弹窗（桌面）" : "顶部卡片"));
        }
        // 只有底部大弹窗加载自定义图片，顶部小卡片不显示图片。
        // 固定为原来的大档（基准尺寸的 160%）。
        int iconPx = iconSize(context);
        Bitmap icon = style == DiagStore.STYLE_BOTTOM
                ? loadImage(context,
                        cfg != null ? cfg.getString(DiagStore.DEV_IMAGE, "") : "",
                        iconPx)
                : null;
        popup().post(() -> {
            try {
                showInternal(context, address, fallbackName, battery, cfg, icon, iconPx, style,
                        requestedAt);
            } catch (Throwable t) {
                HookEngine.log("popup", "显示失败: " + t);
            }
        });
    }

    /** 自动模式：桌面（Launcher 在前台）用底部大弹窗，其他应用用顶部小卡片。 */
    private static int resolveStyle(Context context, int style) {
        if (style != DiagStore.STYLE_AUTO) {
            return style;
        }
        return isHomeVisible(context) ? DiagStore.STYLE_BOTTOM : DiagStore.STYLE_TOP;
    }

    private static boolean isHomeVisible(Context context) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo info = context.getPackageManager()
                    .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info == null || info.activityInfo == null) {
                return false;
            }
            String launcher = info.activityInfo.packageName;
            if (launcher == null || "android".equals(launcher)) {
                return false;
            }
            ActivityManager am =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return false;
            }
            // 首选：直接读前台任务栈顶 Activity（部分系统 uid 可用）。
            try {
                java.util.List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty()
                        && tasks.get(0).topActivity != null) {
                    String top = tasks.get(0).topActivity.getPackageName();
                    HookEngine.log("popup", "前台=" + top + " launcher=" + launcher);
                    return top.equals(launcher);
                }
            } catch (Throwable ignored) {
            }
            // 兜底：按 Launcher 进程的重要级别判断（仅当前台级别才算桌面）。
            for (ActivityManager.RunningAppProcessInfo proc : am.getRunningAppProcesses()) {
                String name = proc.processName;
                if (name != null
                        && (name.equals(launcher) || name.startsWith(launcher + ":"))) {
                    HookEngine.log("popup", "launcher 进程 importance=" + proc.importance);
                    return proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 电量广播到达时刷新正在展示的弹窗。 */
    static void updateBattery(String address, int level) {
        popup().post(() -> {
            if (level < 0 || batteryView == null || currentView == null || multiBatteryShown) {
                return;
            }
            if (address == null || currentAddress == null
                    || !address.equalsIgnoreCase(currentAddress)) {
                return;
            }
            batteryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, singleBatterySizeSp);
            batteryView.setText(level + "%");
            refreshBatteryIcon(level);
            TextView updated = batteryView;
            updated.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120).start();
            updated.postDelayed(() -> updated.animate()
                    .scaleX(1f).scaleY(1f).setDuration(120).start(), 130);
        });
    }

    /** 收到三星 SPP 数据后，刷新当前设备的分项电量。 */
    static void updateBatteries(String address) {
        popup().post(() -> {
            if (batteryView != null && currentView != null && address.equals(currentAddress)) {
                renderSppBattery();
            }
        });
    }

    static boolean isSamsungBuds(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.US);
        return lower.contains("galaxy buds") || lower.contains("samsung");
    }

    // 每项按最大读数预留宽度，避免数值更新时挤动其他读数和设备名。
    private static final class BatteryValue extends ReplacementSpan {
        final String value;
        int opacity = 255;

        BatteryValue(View owner, int level) {
            value = level >= 0 && level <= 100 ? level + "%" : "--";
            if (owner.isLaidOut() && level >= 0) {
                opacity = 0;
                ValueAnimator fade = ValueAnimator.ofInt(0, 255);
                fade.setDuration(190);
                fade.addUpdateListener(frame -> {
                    opacity = (int) frame.getAnimatedValue();
                    owner.invalidate();
                });
                fade.start();
            }
        }

        void drawCentered(Canvas canvas, Paint paint, float center, float baseline) {
            int alpha = paint.getAlpha();
            paint.setAlpha(alpha * opacity / 255);
            canvas.drawText(value, center - paint.measureText(value) / 2, baseline, paint);
            paint.setAlpha(alpha);
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) paint.getFontMetricsInt(fm);
            return (int) Math.ceil(paint.measureText("100%"));
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                         int top, int y, int bottom, Paint paint) {
            drawCentered(canvas, paint, x + paint.measureText("100%") / 2, y);
        }
    }

    private static void setBudsText(TextView view, ImageView icon, boolean bottom,
                                    int left, int right, int box) {
        if (icon != null) icon.setVisibility(View.GONE);
        if (bottom) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            setBatteryRow(view, new String[]{"左 ", "  右 ", "  盒 "}, left, right, box);
        } else {
            ((TopBatteryBadge) view.getParent()).showReadings(left, right, box);
        }
    }

    private static void setBatteryRow(TextView view, String[] labels, int... levels) {
        CharSequence old = view.getText();
        BatteryValue[] previous = old instanceof Spanned spans
                ? spans.getSpans(0, old.length(), BatteryValue.class) : new BatteryValue[0];
        SpannableStringBuilder text = new SpannableStringBuilder();
        for (int i = 0; i < levels.length; i++) {
            text.append(labels[i]);
            String value = levels[i] >= 0 && levels[i] <= 100 ? levels[i] + "%" : "--";
            BatteryValue span;
            if (previous.length == levels.length && previous[i].value.equals(value)) {
                span = previous[i];
            } else {
                span = new BatteryValue(view, levels[i]);
            }
            text.append(value, span, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (!TextUtils.equals(old, text)) view.setText(text);
    }

    // 单电量和等待提示用普通文本。分项读数直接绘制，左右耳共享一条基线。
    private static final class TopBatteryBadge extends FrameLayout {
        private final TextView single;
        private final int maxWidth;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint.FontMetrics metrics = new Paint.FontMetrics();
        private final int[] levels = {-2, -2, -2};
        private final BatteryValue[] readings = new BatteryValue[3];
        private float rowStep;
        private float labelWidth;
        private float valueWidth;
        private float gap;

        TopBatteryBadge(Context context, TextView level, int background, int limit) {
            super(context);
            single = level;
            maxWidth = limit;
            paint.setColor(level.getCurrentTextColor());
            paint.setTypeface(level.getTypeface());
            setBackground(cardBackground(context, background, 20));
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
            setWillNotDraw(false);
            addView(single, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        }

        void showReadings(int left, int right, int box) {
            int[] next = {left, right, box};
            for (int i = 0; i < next.length; i++) {
                if (readings[i] == null || next[i] != levels[i]) {
                    readings[i] = new BatteryValue(this, next[i]);
                    levels[i] = next[i];
                }
            }
            if (single.getVisibility() != GONE) {
                single.setVisibility(GONE);
                requestLayout();
            }
            setContentDescription("左耳 " + readings[0].value + "，右耳 " + readings[1].value
                    + "，充电盒 " + readings[2].value);
            invalidate();
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                    ? maxWidth : Math.min(maxWidth, MeasureSpec.getSize(widthSpec));
            if (readings[0] == null) {
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), heightSpec);
                return;
            }
            int padding = getPaddingLeft() + getPaddingRight();
            float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12,
                    getResources().getDisplayMetrics());
            float lineWidth;
            while (true) {
                paint.setTextSize(size);
                labelWidth = Math.max(paint.measureText("左 "), Math.max(
                        paint.measureText("右 "), paint.measureText("盒 ")));
                valueWidth = paint.measureText("100%");
                gap = size * 0.65f;
                lineWidth = 2 * (labelWidth + valueWidth) + gap;
                if (lineWidth <= width - padding || size <= 1f) break;
                size = Math.max(1f, size - 1f);
            }
            paint.getFontMetrics(metrics);
            rowStep = metrics.descent - metrics.ascent + dp(getContext(), 2);
            int height = (int) Math.ceil(2 * rowStep) + getPaddingTop() + getPaddingBottom();
            setMeasuredDimension(resolveSize((int) Math.ceil(lineWidth) + padding, widthSpec),
                    resolveSize(height, heightSpec));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (readings[0] == null) return;
            float center = getWidth() / 2f;
            float first = (getHeight() - rowStep - metrics.ascent - metrics.descent) / 2f;
            float offset = (labelWidth + valueWidth + gap) / 2f;
            drawItem(canvas, "左", readings[0], center - offset, first);
            drawItem(canvas, "右", readings[1], center + offset, first);
            drawItem(canvas, "盒", readings[2], center, first + rowStep);
        }

        private void drawItem(Canvas canvas, String label, BatteryValue value, float center, float y) {
            float start = center - (labelWidth + paint.measureText(value.value)) / 2f;
            canvas.drawText(label, start, y, paint);
            value.drawCentered(canvas, paint, center + labelWidth / 2f, y);
        }
    }

    private static void renderSppBattery() {
        HookEngine.SppBattery battery = HookEngine.sppBatteryFor(currentAddress);
        if (!multiBatteryShown || dismissing || battery == null
                || battery.receivedAt() < currentRequestTime) return;
        int box = battery.caseForPopup(currentRequestTime);
        // 全部无效的报文不触发切换，也不清空已经显示的读数。
        if (battery.left() < 0 && battery.right() < 0 && box < 0) return;
        setBudsText(batteryView, batteryIconView, bottomStyle, battery.left(), battery.right(), box);
    }

    static int iconSize(Context context) {
        return Math.round(dp(context, 88) * 160 / 100f);
    }

    private static final class CardContent {
        final LinearLayout card;
        final TextView level;
        final ImageView icon;
        final WindowManager.LayoutParams params;

        CardContent(LinearLayout card, TextView level, ImageView icon, WindowManager.LayoutParams params) {
            this.card = card;
            this.level = level;
            this.icon = icon;
            this.params = params;
        }
    }

    // 预览只在编辑窗口上方展示，不接触蓝牙进程的电量和弹窗状态。
    static void preview(Dialog editor, String name, Bitmap icon, boolean buds) {
        Context context = editor.getContext();
        View anchor = editor.getWindow().getDecorView();
        anchor.getWindowInsetsController().hide(android.view.WindowInsets.Type.ime());
        FrameLayout layer = new FrameLayout(context);
        // 使用整屏坐标，避免编辑对话框的边界和系统栏重复偏移预览卡片。
        Dialog popup = new Dialog(context, android.R.style.Theme_Material_NoActionBar) {
            private boolean closing;

            @Override
            public void cancel() {
                if (closing || !isShowing()) return;
                closing = true;
                View top = layer.getChildAt(0);
                View bottom = layer.getChildAt(1);
                top.animate().cancel();
                bottom.animate().cancel();
                top.animate().alpha(0f).setDuration(180).start();
                bottom.animate().translationY(bottomExitTranslation(layer, bottom))
                        .setDuration(280).setInterpolator(new DecelerateInterpolator(1.5f))
                        .withEndAction(this::dismiss).start();
            }
        };
        Window window = popup.getWindow();
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.setFitInsetsTypes(0);
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        attrs.windowAnimations = 0;
        window.setAttributes(attrs);
        window.setStatusBarColor(0);
        window.setNavigationBarColor(0);
        window.setNavigationBarContrastEnforced(false);
        popup.setContentView(layer);
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        int sampleBattery = 85;
        for (boolean bottom : new boolean[]{false, true}) {
            CardContent content = buildCard(context, name, sampleBattery, icon, iconSize(context), bottom);
            if (buds) {
                setBudsText(content.level, content.icon, bottom, 85, 90, 75);
            }
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    content.params.width, FrameLayout.LayoutParams.WRAP_CONTENT, content.params.gravity);
            if (bottom) {
                params.bottomMargin = bottomCardMargin(context);
            } else {
                params.topMargin = content.params.y;
            }
            layer.addView(content.card, params);
            content.card.setTranslationY(dp(context, bottom ? 16 : -16));
            content.card.animate().translationY(0).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(1.8f)).start();
        }
        layer.setContentDescription("弹窗预览，电量为示例，点击关闭");
        layer.setOnClickListener(v -> popup.cancel());
        Runnable dismiss = popup::cancel;
        View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {}
            public void onViewDetachedFromWindow(View v) { popup.dismiss(); }
        };
        anchor.addOnAttachStateChangeListener(listener);
        popup.setOnDismissListener(d -> {
            anchor.removeCallbacks(dismiss);
            anchor.removeOnAttachStateChangeListener(listener);
        });
        popup.show();
        int bars = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        window.getInsetsController().setSystemBarsAppearance(
                anchor.getWindowInsetsController().getSystemBarsAppearance(), bars);
        anchor.postDelayed(dismiss, AUTO_DISMISS_MS);
    }

    private static CardContent buildCard(Context context, String displayName, int battery,
                                         Bitmap icon, int iconPx, boolean bottom) {
        boolean dark = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        // 弹窗运行在蓝牙进程，直接使用与应用主题对应的浅色和深色色值。
        int bgColor = dark ? 0xFF1B1C27 : 0xFFF3F3FC;
        int titleColor = dark ? 0xFFE3E3F0 : 0xFF1A1B26;
        int subColor = dark ? 0xFFC4C6DA : 0xFF44475B;
        int containerColor = dark ? 0xFF263AA5 : 0xFFDEE3FF;
        int accentColor = dark ? 0xFFDEE3FF : 0xFF101C62;

        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        LinearLayout card;
        TextView levelView;
        ImageView batteryIcon = null;
        WindowManager.LayoutParams lp;

        if (bottom) {
            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 24));
            card.setBackground(cardBackground(context, bgColor, 28));

            if (icon != null) {
                int box = iconPx;
                int viewW;
                int viewH;
                if (icon.getWidth() >= icon.getHeight()) {
                    viewW = box;
                    viewH = Math.max(1,
                            Math.round(box * (float) icon.getHeight() / icon.getWidth()));
                } else {
                    viewH = box;
                    viewW = Math.max(1,
                            Math.round(box * (float) icon.getWidth() / icon.getHeight()));
                }
                card.addView(imageView(context, icon, 20),
                        new LinearLayout.LayoutParams(viewW, viewH));
            }

            TextView nameView = new TextView(context);
            nameView.setText(displayName);
            nameView.setTextColor(titleColor);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            nameParams.topMargin = icon != null ? dp(context, 14) : 0;
            card.addView(nameView, nameParams);

            TextView subView = new TextView(context);
            subView.setText("已连接");
            subView.setTextColor(subColor);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            subView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            subParams.topMargin = dp(context, 6);
            card.addView(subView, subParams);

            levelView = new TextView(context);
            levelView.setText(battery >= 0 ? battery + "%" : "—");
            levelView.setTextColor(accentColor);
            levelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            levelView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            levelView.setGravity(Gravity.CENTER);

            // 单值电量（如头戴耳机没有 L/R）配一个电池图标，避免只显示一个百分比。
            LinearLayout levelRow = new LinearLayout(context);
            levelRow.setOrientation(LinearLayout.HORIZONTAL);
            levelRow.setGravity(Gravity.CENTER);
            levelRow.setBaselineAligned(false);
            levelRow.setBackground(cardBackground(context, containerColor, 24));
            levelRow.setPadding(dp(context, 20), dp(context, 10), dp(context, 20), dp(context, 10));
            batteryIcon = new ImageView(context);
            batteryIcon.setImageDrawable(batteryDrawable(context, accentColor, battery));
            batteryIcon.setVisibility(battery >= 0 ? View.VISIBLE : View.GONE);
            LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(
                    dp(context, 22), dp(context, 12));
            iconParams.rightMargin = dp(context, 6);
            levelRow.addView(batteryIcon, iconParams);
            levelRow.addView(levelView, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            LinearLayout.LayoutParams levelParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            levelParams.topMargin = dp(context, 16);
            card.addView(levelRow, levelParams);
            alignBatteryIcon(batteryIcon, levelView);

            lp = new WindowManager.LayoutParams(
                    Math.min(dp(context, 420), screenWidth - dp(context, 32)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            // 让动画在物理屏幕底边裁切，而不是在导航栏上缘裁切。
            lp.setFitInsetsTypes(0);
        } else {
            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14));
            card.setBackground(cardBackground(context, bgColor, 24));

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            card.addView(texts, textsParams);

            TextView nameView = new TextView(context);
            nameView.setText(displayName);
            nameView.setTextColor(titleColor);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(nameView);

            TextView subView = new TextView(context);
            subView.setText("已连接");
            subView.setTextColor(subColor);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            subParams.topMargin = dp(context, 4);
            texts.addView(subView, subParams);

            levelView = new TextView(context);
            levelView.setText(battery >= 0 ? battery + "%" : "—");
            levelView.setTextColor(accentColor);
            levelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            levelView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            levelView.setGravity(Gravity.CENTER);
            TopBatteryBadge topBattery = new TopBatteryBadge(context, levelView,
                    containerColor, Math.min(dp(context, 184), screenWidth / 2));
            LinearLayout.LayoutParams badge = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            badge.setMarginStart(dp(context, 12));
            card.addView(topBattery, badge);

            lp = new WindowManager.LayoutParams(
                    Math.min(dp(context, 360), screenWidth - dp(context, 32)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(context, 72);
        }

        return new CardContent(card, levelView, batteryIcon, lp);
    }

    private static void showInternal(Context context, String address, String fallbackName,
                                     int battery, Bundle cfg, Bitmap icon, int iconPx, int style,
                                     long requestedAt) {
        removeNow();

        WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            HookEngine.log("popup", "WindowManager 不可用");
            return;
        }

        String nameOverride = cfg != null ? cfg.getString(DiagStore.DEV_NAME, "") : "";
        String displayName = TextUtils.isEmpty(nameOverride) ? fallbackName : nameOverride;
        boolean bottom = style == DiagStore.STYLE_BOTTOM;
        singleBatterySizeSp = bottom ? 20 : 16;

        CardContent content = buildCard(context, displayName, battery, icon, iconPx, bottom);
        LinearLayout card = content.card;
        WindowManager.LayoutParams lp = content.params;
        TextView levelView = content.level;
        ImageView batteryIcon = content.icon;
        windowManager = wm;
        currentView = card;
        currentParams = lp;
        baseY = lp.y;
        topYLimit = systemBarHeight(context, "status_bar_height", dp(context, 28)) + dp(context, 2);
        batteryView = levelView;
        batteryIconView = batteryIcon;
        currentAddress = address;
        bottomStyle = bottom;
        multiBatteryShown = isSamsungBuds(fallbackName);
        currentRequestTime = requestedAt;
        if (multiBatteryShown) {
            if (batteryIcon != null) batteryIcon.setVisibility(View.GONE);
            levelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, bottom ? 16 : 12);
            levelView.setText("电量 --");
            renderSppBattery();
        }

        currentWindow = card;
        if (bottom) {
            FrameLayout container = new FrameLayout(context);
            FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            int gap = dp(context, BOTTOM_CARD_GAP_DP);
            cardParams.bottomMargin = bottomCardMargin(context);
            container.addView(card, cardParams);
            currentWindow = container;
            card.setTranslationY(gap);
            wm.addView(container, lp);
            animateBottomCard(card, 0f, 220, new DecelerateInterpolator(1.8f), null);
        } else {
            lp.y = baseY - dp(context, 16);
            wm.addView(card, lp);
            animateWindowY(lp.y, baseY, 220, new DecelerateInterpolator(1.8f), null);
        }
        attachGestures(card, bottom);

        dismissTask = PopupView::dismiss;
        popup().postDelayed(dismissTask, AUTO_DISMISS_MS);
    }

    /** 平滑移动窗口位置；窗口移动不会裁切卡片，圆角全程保持。 */
    private static void animateWindowY(int from, int to, int duration,
                                       Interpolator interpolator, Runnable endAction) {
        cancelWindowAnimation();
        if (windowManager == null || currentView == null || currentParams == null) {
            return;
        }
        ValueAnimator animator = ValueAnimator.ofInt(from, to).setDuration(duration);
        if (interpolator != null) {
            animator.setInterpolator(interpolator);
        }
        animator.addUpdateListener(a -> {
            if (windowManager == null || currentView == null || currentParams == null) {
                return;
            }
            currentParams.y = (int) a.getAnimatedValue();
            try {
                windowManager.updateViewLayout(currentView, currentParams);
            } catch (Throwable ignored) {
            }
        });
        startMotion(animator, endAction);
    }

    /** 底部窗口保持原位，只更新卡片的绘制位移。 */
    private static void animateBottomCard(View card, float target, int duration,
                                          Interpolator interpolator, Runnable endAction) {
        cancelWindowAnimation();
        ValueAnimator animator = ValueAnimator.ofFloat(card.getTranslationY(), target);
        animator.setDuration(duration);
        animator.setInterpolator(interpolator);
        animator.addUpdateListener(a -> card.setTranslationY((float) a.getAnimatedValue()));
        startMotion(animator, endAction);
    }

    private static void startMotion(ValueAnimator animator, Runnable endAction) {
        if (endAction != null) {
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    endAction.run();
                }
            });
        }
        windowAnimator = animator;
        animator.start();
    }

    private static void cancelWindowAnimation() {
        if (windowAnimator != null) {
            windowAnimator.removeAllListeners();
            windowAnimator.cancel();
            windowAnimator = null;
        }
    }

    /** 滑动手势：跟手拖动，超过阈值或快速甩动即飞出关闭；不响应单击。 */
    private static void attachGestures(View card, boolean bottom) {
        card.setOnTouchListener((v, event) -> {
            if (dismissing) {
                // 已经在飞出/退场中，忽略后续触摸。
                return true;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawY = event.getRawY();
                    cancelWindowAnimation();
                    dragStartY = currentParams != null ? currentParams.y : baseY;
                    dragStartTranslationY = card.getTranslationY();
                    recycleTracker();
                    velocityTracker = VelocityTracker.obtain();
                    velocityTracker.addMovement(event);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(event);
                    }
                    // 只允许沿关闭方向直上直下：底部卡片往下滑、顶部卡片往上滑。
                    // 一个卡片高度内 1:1 跟手，超出后加阻尼，快速滑动不会拖沓。
                    float dy = event.getRawY() - downRawY;
                    float signed = bottom ? Math.max(dy, 0f) : Math.min(dy, 0f);
                    float height = Math.max(card.getHeight(), 1f);
                    float abs = Math.abs(signed);
                    float offset = abs > height
                            ? Math.signum(signed) * (height + (abs - height) * 0.3f)
                            : signed;
                    if (bottom) {
                        card.setTranslationY(dragStartTranslationY + offset);
                    } else if (currentParams != null) {
                        // 顶部卡片不越过状态栏，上移时同步淡出。
                        int candidateY = Math.max(dragStartY + Math.round(offset), topYLimit);
                        currentParams.y = candidateY;
                        try {
                            windowManager.updateViewLayout(card, currentParams);
                        } catch (Throwable ignored) {
                        }
                        int span = Math.max(1, baseY - topYLimit);
                        float progress = Math.min(1f,
                                Math.max(0f, (baseY - candidateY) / (float) span));
                        card.setAlpha(1f - progress);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    float velocityY = 0f;
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(event);
                        velocityTracker.computeCurrentVelocity(1000);
                        velocityY = velocityTracker.getYVelocity();
                        recycleTracker();
                    }
                    if (!dismissing) {
                        settleOrDismiss(card, bottom, velocityY);
                    }
                    return true;
                }
                default:
                    return true;
            }
        });
    }

    private static void recycleTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    /** 松手后判断位移是否达到关闭阈值、或速度足够，否则平滑回到原位。 */
    private static void settleOrDismiss(View card, boolean bottom, float velocityY) {
        if (dismissing || currentParams == null) {
            return;
        }
        float moved = bottom ? card.getTranslationY() : Math.abs(currentParams.y - baseY);
        boolean verticalEnough = moved > card.getHeight() * SWIPE_DISMISS_FRACTION;
        boolean fastEnough = bottom
                ? velocityY > FLING_VELOCITY_PX_PER_S
                : velocityY < -FLING_VELOCITY_PX_PER_S;
        if (verticalEnough || fastEnough) {
            flyOutAndDismiss(card, bottom, velocityY);
        } else if (bottom) {
            animateBottomCard(card, 0f, 200, new DecelerateInterpolator(1.6f), null);
        } else {
            // 未达阈值：平滑回到原位，顶部卡片同步恢复不透明。
            animateWindowY(currentParams.y, baseY, 200,
                    new DecelerateInterpolator(1.6f), null);
            if (!bottom) {
                card.animate().alpha(1f).setDuration(200).start();
            }
        }
    }

    /** 沿关闭方向直上直下移出屏幕后移除窗口；velocityY 用于衔接甩动速度。 */
    private static void flyOutAndDismiss(View card, boolean bottom, float velocityY) {
        if (dismissTask != null) {
            popup().removeCallbacks(dismissTask);
            dismissTask = null;
        }
        if (dismissing || currentParams == null) {
            return;
        }
        dismissing = true;
        if (!bottom) {
            // 顶部卡片：拖动时已随进度淡出，这里补完剩余淡出后移除。
            fadeOutAndRemove(card, 120);
            return;
        }
        float targetY = bottomExitTranslation(currentWindow, card);
        float remaining = targetY - card.getTranslationY();
        if (remaining <= 0) {
            removeViewAndReset(card);
            return;
        }
        // 甩动时按“剩余距离 / 手指速度”估时长（120~260ms），让动画接上手指的动量。
        int duration = velocityY != 0f
                ? Math.max(120, Math.min(260,
                        Math.round(remaining / Math.abs(velocityY) * 1000f)))
                : 200;
        animateBottomCard(card, targetY, duration,
                new DecelerateInterpolator(1.6f), () -> removeViewAndReset(card));
    }

    private static float bottomExitTranslation(View container, View card) {
        return container.getHeight() - card.getTop() + dp(card.getContext(), 12);
    }

    private static void removeViewAndReset(View card) {
        if (currentView == card) {
            try {
                windowManager.removeView(currentWindow);
            } catch (Throwable ignored) {
            }
            currentWindow = null;
            windowManager = null;
            currentView = null;
            currentParams = null;
            baseY = 0;
            batteryView = null;
            batteryIconView = null;
            currentAddress = null;
            multiBatteryShown = false;
        }
        dismissing = false;
    }

    private static int bottomCardMargin(Context context) {
        return navBarHeight(context) + dp(context, BOTTOM_CARD_GAP_DP);
    }

    /** 底部弹窗需要避让的导航条/手势条高度。 */
    private static int navBarHeight(Context context) {
        return Math.max(systemBarHeight(context, "navigation_bar_height", dp(context, 12)),
                dp(context, 12));
    }

    private static int systemBarHeight(Context context, String dimenName, int fallback) {
        int id = context.getResources().getIdentifier(dimenName, "dimen", "android");
        return id > 0 ? context.getResources().getDimensionPixelSize(id) : fallback;
    }

    /** 单值电量文字旁的电池图标：外框加按比例填充，颜色跟随电量文字。 */
    private static Drawable batteryDrawable(Context context, int color, int level) {
        return new BatteryDrawable(color, level, Math.max(1f, dp(context, 1.2f)));
    }

    /** 电量更新时同步图标与可见性；未知电量只显示占位符。 */
    private static void refreshBatteryIcon(int level) {
        if (batteryIconView == null) {
            return;
        }
        if (level < 0) {
            batteryIconView.setVisibility(View.GONE);
            return;
        }
        batteryIconView.setImageDrawable(batteryDrawable(batteryIconView.getContext(),
                batteryView.getCurrentTextColor(), level));
        batteryIconView.setVisibility(View.VISIBLE);
    }

    /** 字体上方留白多于下方，按控件居中会让图标偏高，这里按数字墨迹中心校正。 */
    private static void alignBatteryIcon(final ImageView icon, final TextView text) {
        text.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int height = text.getHeight();
                int baseline = text.getBaseline();
                if (height <= 0 || baseline < 0) {
                    return;
                }
                text.removeOnLayoutChangeListener(this);
                Rect ink = new Rect();
                text.getPaint().getTextBounds("0", 0, 1, ink);
                float inkCenter = baseline + (ink.top + ink.bottom) / 2f;
                icon.setTranslationY(inkCenter - height / 2f);
            }
        });
    }

    /** 运行在蓝牙进程，拿不到本模块的资源，因此电池图标直接用 Canvas 绘制。 */
    private static final class BatteryDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float strokeWidth;
        private final int level;

        BatteryDrawable(int color, int level, float strokeWidth) {
            paint.setColor(color);
            this.level = level;
            this.strokeWidth = strokeWidth;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            float capWidth = bounds.width() * 0.1f;
            float radius = bounds.height() * 0.32f;
            float inset = strokeWidth / 2f;
            RectF body = new RectF(bounds.left + inset, bounds.top + inset,
                    bounds.right - capWidth - inset, bounds.bottom - inset);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeWidth);
            canvas.drawRoundRect(body, radius, radius, paint);

            paint.setStyle(Paint.Style.FILL);
            float capHalf = bounds.height() * 0.18f;
            canvas.drawRoundRect(new RectF(body.right + strokeWidth,
                    bounds.centerY() - capHalf, bounds.right, bounds.centerY() + capHalf),
                    capHalf, capHalf, paint);

            float innerLeft = body.left + strokeWidth * 1.5f;
            float innerWidth = body.width() - strokeWidth * 3f;
            float fillWidth = innerWidth * Math.max(0, Math.min(100, level)) / 100f;
            if (fillWidth > 0) {
                float fillRadius = Math.max(1f, radius * 0.5f);
                canvas.drawRoundRect(new RectF(innerLeft, body.top + strokeWidth * 1.5f,
                                innerLeft + fillWidth, body.bottom - strokeWidth * 1.5f),
                        fillRadius, fillRadius, paint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static ImageView imageView(Context context, Bitmap bitmap, float radiusDp) {
        ImageView image = new ImageView(context);
        image.setImageBitmap(bitmap);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setClipToOutline(true);
        GradientDrawable frame = new GradientDrawable();
        frame.setColor(0x00000000);
        frame.setCornerRadius(dp(context, radiusDp));
        image.setBackground(frame);
        return image;
    }

    private static GradientDrawable cardBackground(Context context, int color,
                                                   float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(context, radiusDp));
        return bg;
    }

    /** 超时关闭：窗口轻微滑出后移除。 */
    private static void dismiss() {
        if (dismissTask != null) {
            popup().removeCallbacks(dismissTask);
            dismissTask = null;
        }
        if (windowManager == null || currentView == null || currentParams == null || dismissing) {
            return;
        }
        dismissing = true;
        final View view = currentView;
        if (!bottomStyle) {
            fadeOutAndRemove(view, 180);
            return;
        }
        // 卡片滑出容器后再移除窗口。
        float targetY = bottomExitTranslation(currentWindow, view);
        if (view.getTranslationY() >= targetY) {
            removeViewAndReset(view);
            return;
        }
        animateBottomCard(view, targetY, 280,
                new DecelerateInterpolator(1.5f), () -> removeViewAndReset(view));
    }

    /** 原地淡出后移除窗口（仅顶部样式使用）。 */
    private static void fadeOutAndRemove(View card, int duration) {
        card.animate().alpha(0f).setDuration(duration)
                .withEndAction(() -> removeViewAndReset(card)).start();
    }

    /** 展示新弹窗前的瞬时移除，不做动画，避免新旧窗口重叠。 */
    private static void removeNow() {
        if (dismissTask != null) {
            popup().removeCallbacks(dismissTask);
            dismissTask = null;
        }
        cancelWindowAnimation();
        if (windowManager != null && currentWindow != null) {
            try {
                windowManager.removeView(currentWindow);
            } catch (Throwable ignored) {
            }
        }
        currentWindow = null;
        windowManager = null;
        currentView = null;
        currentParams = null;
        baseY = 0;
        batteryView = null;
        batteryIconView = null;
        currentAddress = null;
        multiBatteryShown = false;
        dismissing = false;
    }

    /** 配置或图片变更后清空缓存。 */
    static void clearCache() {
        synchronized (ICON_CACHE) {
            ICON_CACHE.clear();
        }
    }

    private static Bitmap loadImage(Context context, String uriString, int targetPx) {
        if (TextUtils.isEmpty(uriString)) {
            return null;
        }
        String cacheKey = uriString + "#" + targetPx;
        synchronized (ICON_CACHE) {
            Bitmap cached = ICON_CACHE.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        try {
            Uri uri = Uri.parse(uriString);
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= targetPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bitmap;
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                bitmap = BitmapFactory.decodeStream(in, null, opts);
            }
            if (bitmap != null) {
                synchronized (ICON_CACHE) {
                    if (ICON_CACHE.size() > 6) {
                        ICON_CACHE.clear();
                    }
                    ICON_CACHE.put(cacheKey, bitmap);
                }
            }
            return bitmap;
        } catch (Throwable t) {
            HookEngine.log("popup", "图片加载失败: " + t);
            return null;
        }
    }

    private static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}

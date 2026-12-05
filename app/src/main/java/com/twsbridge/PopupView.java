package com.twsbridge;

import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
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
    private static String currentAddress;
    private static long currentRequestTime;
    private static int singleBatterySizeSp;
    private static int compactBatterySizeSp;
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
        int iconPx = Math.round(dp(context, 88) * 160 / 100f);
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
            batteryView.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120).start();
            batteryView.postDelayed(() -> batteryView.animate()
                    .scaleX(1f).scaleY(1f).setDuration(120).start(), 130);
        });
    }

    /** 三星 SPP 解析出的左/右/盒三值电量，收到后替换单值显示。 */
    static void updateBatteries(String address) {
        popup().post(() -> {
            if (batteryView != null && currentView != null && address.equals(currentAddress)) {
                renderSppBattery();
            }
        });
    }

    private static void renderSppBattery() {
        HookEngine.SppBattery battery = HookEngine.sppBatteryFor(currentAddress);
        if (battery == null) {
            return;
        }
        int box = battery.caseForPopup(currentRequestTime);
        if (battery.left() < 0 && battery.right() < 0 && box < 0) {
            return;
        }
        multiBatteryShown = true;
        batteryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, compactBatterySizeSp);
        batteryView.setText(formatBatteries(battery.left(), battery.right(), box, !bottomStyle));
    }

    private static String formatBatteries(int left, int right, int box, boolean twoLines) {
        String lr = "L " + pct(left) + "  R " + pct(right);
        if (box < 0) {
            return lr;
        }
        return twoLines ? lr + "\nCase " + pct(box) : lr + "  Case " + pct(box);
    }

    private static String pct(int value) {
        return value >= 0 && value <= 100 ? value + "%" : "—";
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

        boolean dark = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int bgColor = dark ? 0xF2222224 : 0xF2FFFFFF;
        int titleColor = dark ? 0xFFF5F5F5 : 0xFF111111;
        int subColor = dark ? 0xFFAEAEAE : 0xFF666666;
        int strokeColor = dark ? 0x33FFFFFF : 0x14000000;

        String nameOverride = cfg != null ? cfg.getString(DiagStore.DEV_NAME, "") : "";
        String displayName = TextUtils.isEmpty(nameOverride) ? fallbackName : nameOverride;
        int accentColor = dark ? 0xFF8AB4FF : 0xFF1F6FEB;
        boolean bottom = style == DiagStore.STYLE_BOTTOM;

        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        LinearLayout card;
        TextView levelView;
        WindowManager.LayoutParams lp;

        if (bottom) {
            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 24));
            card.setBackground(cardBackground(context, bgColor, strokeColor, 28));
            card.setElevation(dp(context, 16));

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
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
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
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            subView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            subParams.topMargin = dp(context, 6);
            card.addView(subView, subParams);

            levelView = new TextView(context);
            levelView.setText(battery >= 0 ? battery + "%" : "—");
            levelView.setTextColor(accentColor);
            levelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
            levelView.setTypeface(Typeface.DEFAULT_BOLD);
            levelView.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams levelParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            levelParams.topMargin = dp(context, 10);
            card.addView(levelView, levelParams);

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
            card.setBackground(cardBackground(context, bgColor, strokeColor, 22));
            card.setElevation(dp(context, 12));

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            card.addView(texts, textsParams);

            TextView nameView = new TextView(context);
            nameView.setText(displayName);
            nameView.setTextColor(titleColor);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(nameView);

            TextView subView = new TextView(context);
            subView.setText("已连接");
            subView.setTextColor(subColor);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            subParams.topMargin = dp(context, 4);
            texts.addView(subView, subParams);

            levelView = new TextView(context);
            levelView.setText(battery >= 0 ? battery + "%" : "—");
            levelView.setTextColor(accentColor);
            levelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            levelView.setTypeface(Typeface.DEFAULT_BOLD);
            levelView.setGravity(Gravity.END);
            levelView.setPadding(dp(context, 12), 0, 0, 0);
            card.addView(levelView);

            lp = new WindowManager.LayoutParams(
                    Math.min(dp(context, 320), screenWidth - dp(context, 40)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = dp(context, 72);
        }

        windowManager = wm;
        currentView = card;
        currentParams = lp;
        baseY = lp.y;
        topYLimit = systemBarHeight(context, "status_bar_height", dp(context, 28)) + dp(context, 2);
        batteryView = levelView;
        currentAddress = address;
        bottomStyle = bottom;
        singleBatterySizeSp = bottom ? 26 : 16;
        compactBatterySizeSp = bottom ? 16 : 12;
        multiBatteryShown = false;

        currentRequestTime = requestedAt;
        renderSppBattery();

        currentWindow = card;
        if (bottom) {
            FrameLayout container = new FrameLayout(context);
            FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            int gap = dp(context, BOTTOM_CARD_GAP_DP);
            cardParams.bottomMargin = navBarHeight(context) + gap;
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
        float targetY = bottomExitTranslation(card);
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

    private static float bottomExitTranslation(View card) {
        return currentWindow.getHeight() - card.getTop() + dp(card.getContext(), 12);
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
            currentAddress = null;
            multiBatteryShown = false;
        }
        dismissing = false;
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

    private static GradientDrawable cardBackground(Context context, int color, int stroke,
                                                   float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(context, radiusDp));
        bg.setStroke(dp(context, 1), stroke);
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
        float targetY = bottomExitTranslation(view);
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

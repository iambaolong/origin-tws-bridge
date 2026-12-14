package com.twsbridge;

import android.animation.ValueAnimator;
import android.view.View;
import android.view.Window;
import android.view.animation.PathInterpolator;
import android.view.animation.DecelerateInterpolator;

import androidx.activity.BackEventCompat;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;

/** 对话框只在确认返回后关闭。 */
final class BackMotion extends OnBackPressedCallback {
    private final AlertDialog dialog;
    private View foreground;
    private float distance;
    private int direction = 1;
    private boolean closing;

    BackMotion(AlertDialog dialog) {
        super(true);
        this.dialog = dialog;
    }

    static void show(AlertDialog dialog) {
        new BackMotion(dialog).show();
    }

    void show() {
        dialog.show();
        foreground = dialog.getWindow().getDecorView();
        distance = 12 * foreground.getResources().getDisplayMetrics().density;
        dialog.getOnBackPressedDispatcher().addCallback(dialog, this);
    }

    void close(Runnable commit) {
        if (closing || !dialog.isShowing()) return;
        closing = true;
        foreground.animate().cancel();
        Window window = dialog.getWindow();
        window.setWindowAnimations(0);
        float dim = window.getAttributes().dimAmount;
        float scale = foreground.getScaleX();
        float alpha = foreground.getAlpha();
        ValueAnimator exit = ValueAnimator.ofFloat(0f, 1f);
        exit.setDuration(180);
        exit.setInterpolator(new PathInterpolator(0.2f, 0f, 0.6f, 1f));
        exit.addUpdateListener(animation -> {
            float t = (float) animation.getAnimatedValue();
            float size = scale + (0.88f - scale) * t;
            foreground.setScaleX(size);
            foreground.setScaleY(size);
            foreground.setAlpha(alpha * (1f - t));
            window.setDimAmount(dim * (1f - t));
        });
        exit.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                commit.run();
            }
        });
        exit.start();
    }

    @Override
    public void handleOnBackStarted(BackEventCompat event) {
        if (closing) return;
        foreground.animate().cancel();
        direction = event.getSwipeEdge() == BackEventCompat.EDGE_RIGHT ? -1 : 1;
        handleOnBackProgressed(event);
    }

    @Override
    public void handleOnBackProgressed(BackEventCompat event) {
        if (closing) return;
        float progress = event.getProgress();
        float scale = 1f - progress * 0.1f;
        foreground.setScaleX(scale);
        foreground.setScaleY(scale);
        foreground.setTranslationX(direction * distance * progress);
        foreground.setAlpha(1f - 0.18f * progress);
    }

    @Override
    public void handleOnBackCancelled() {
        if (closing) return;
        foreground.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
                .setInterpolator(new DecelerateInterpolator()).setDuration(180)
                .start();
    }

    @Override
    public void handleOnBackPressed() {
        close(dialog::cancel);
    }
}

package com.twsbridge;

import static androidx.appcompat.R.attr.colorPrimary;
import static com.google.android.material.R.attr.*;
import static com.google.android.material.R.style.*;

import android.content.res.ColorStateList;
import android.view.Gravity;
import androidx.appcompat.app.AppCompatActivity;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;

import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;


abstract class BridgeActivity extends AppCompatActivity {
    final void applySystemBars() {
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

    final View screenWithToolbar(MaterialToolbar toolbar, View page, int overlap, int maxWidth) {
        LinearLayout screen = column();
        screen.setBackgroundColor(tone(colorSurface));
        toolbar.setTitleTextAppearance(this, TextAppearance_Material3_TitleLarge);
        toolbar.setTitleTextColor(tone(colorOnPrimaryContainer));
        toolbar.setNavigationIconTint(tone(colorOnPrimaryContainer));
        toolbar.setBackgroundResource(R.drawable.toolbar_background);
        toolbar.setMinimumHeight(dp(64));
        toolbar.setClipToOutline(true);
        // 让滚动内容延伸到顶栏下方，圆角外侧直接显示背后的内容。
        toolbar.setZ(1f);
        toolbar.setOutlineAmbientShadowColor(android.graphics.Color.TRANSPARENT);
        toolbar.setOutlineSpotShadowColor(android.graphics.Color.TRANSPARENT);
        int margin = dp(16);
        LinearLayout.LayoutParams barParams = matchWrap();
        barParams.setMargins(margin, dp(8), margin, -overlap);
        screen.addView(toolbar, barParams);

        screen.addView(page, pageParams());

        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            barParams.topMargin = bars.top + dp(8);
            int width = getWindowManager().getCurrentWindowMetrics().getBounds().width()
                    - bars.left - bars.right;
            int gutter = Math.max(margin, (width - dp(maxWidth)) / 2);
            barParams.leftMargin = bars.left + gutter;
            barParams.rightMargin = bars.right + gutter;
            toolbar.setLayoutParams(barParams);
            page.setPadding(barParams.leftMargin, 0, barParams.rightMargin, bars.bottom);
            return insets;
        });
        return screen;
    }

    final LinearLayout.LayoutParams pageParams() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    final int tone(int attr) {
        return MaterialColors.getColor(this, attr, "AppTheme");
    }

    final GradientDrawable rounded(int attr, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(tone(attr));
        background.setCornerRadius(dp(radius));
        return background;
    }

    final LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    final LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    final TextView label(String text, int appearance, int color) {
        TextView view = new TextView(this);
        view.setTextAppearance(appearance);
        view.setTextColor(tone(color));
        view.setText(text);
        return view;
    }

    final ImageView icon(int resource) {
        ImageView image = new ImageView(this);
        image.setImageResource(resource);
        image.setImageTintList(ColorStateList.valueOf(tone(colorPrimary)));
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    final View switchRow(String text, int glyph, MaterialSwitch toggle) {
        LinearLayout line = row();
        line.setMinimumHeight(dp(56));
        line.setPadding(0, 0, 0, dp(8));
        if (glyph != 0) line.addView(icon(glyph));
        TextView title = label(text, TextAppearance_Material3_TitleMedium, colorOnSurface);
        title.setPadding(glyph == 0 ? 0 : dp(12), 0, dp(8), 0);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        line.addView(title, weighted());
        toggle.setContentDescription(text);
        line.addView(toggle);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        line.setOnClickListener(v -> toggle.performClick());
        return line;
    }

    final MaterialButton button(String text, View.OnClickListener listener) {
        MaterialButton button = (MaterialButton) getLayoutInflater().inflate(R.layout.text_action, null);
        button.setText(text);
        button.setOnClickListener(listener);
        return button;
    }

    final LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    final LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    final int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

}

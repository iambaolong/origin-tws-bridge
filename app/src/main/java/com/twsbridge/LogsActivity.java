package com.twsbridge;

import static androidx.appcompat.R.attr.colorError;
import static com.google.android.material.R.attr.*;
import static com.google.android.material.R.style.*;

import androidx.core.view.OneShotPreDrawListener;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;


public class LogsActivity extends BridgeActivity {
    private ScrollView logScroll;
    private TextView logView;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle(R.string.diagnostic_logs);
        toolbar.setNavigationIcon(R.drawable.ic_back);
        toolbar.setNavigationContentDescription(R.string.navigate_back);
        toolbar.setNavigationOnClickListener(v -> finish());
        int overlap = getResources().getDimensionPixelSize(R.dimen.bridge_toolbar_corner);
        // 系统边距应用在外层，日志内容保留自己的顶部和底部留白。
        LinearLayout page = column();
        page.addView(buildLogs(overlap), pageParams());
        setContentView(screenWithToolbar(toolbar, page, overlap, 840));
        applySystemBars();
        refreshLogs(state == null);
    }

    private View buildLogs(int overlap) {
        LinearLayout root = column();
        boolean compact = getResources().getConfiguration().screenHeightDp < 480;
        int gap = dp(compact ? 4 : 16);
        root.setPadding(0, overlap + gap, 0, gap);
        LinearLayout logs = column();
        logs.setBackground(rounded(colorSurfaceContainerLow, 20));
        logs.setPadding(dp(16), compact ? 0 : dp(12), dp(16), gap);
        root.addView(logs, pageParams());
        MaterialSwitch logSwitch = new MaterialSwitch(this);
        logSwitch.setChecked(DiagStore.isLogEnabled(this));
        logs.addView(switchRow("记录诊断日志", 0, logSwitch), matchWrap());
        logSwitch.setOnCheckedChangeListener((v, checked) -> {
            DiagStore.setLogEnabled(this, checked);
        });
        LinearLayout actions = row();
        actions.addView(button("刷新", v -> refreshLogs(true)), weighted());
        actions.addView(button("复制", v -> copyLog()), weighted());
        actions.addView(button("分享", v -> shareLog()), weighted());
        MaterialButton clear = button("清空", v -> BackMotion.show(new MaterialAlertDialogBuilder(this)
                .setTitle("清空诊断日志？")
                .setMessage("已记录的日志将被删除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", (dialog, which) -> {
                    DiagStore.clearLog(this);
                    refreshLogs(true);
                }).create()));
        clear.setTextColor(tone(colorError));
        actions.addView(clear, weighted());
        logView = label("暂无日志", TextAppearance_Material3_BodySmall, colorOnSurfaceVariant);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(12), dp(12), dp(12), dp(12));
        logScroll = new ScrollView(this);
        logScroll.setId(R.id.logs_scroll);
        logScroll.setVerticalScrollBarEnabled(false);
        logScroll.setBackground(rounded(colorSurfaceContainerHigh, 12));
        logScroll.setClipToOutline(true);
        logScroll.addView(logView, matchWrap());
        logs.addView(logScroll, pageParams());
        actions.setPadding(0, dp(compact ? 4 : 8), 0, 0);
        logs.addView(actions, matchWrap());
        return root;
    }

    private void refreshLogs(boolean scrollToLatest) {
        String text = DiagStore.readLog(this);
        String display = text.isEmpty() ? "暂无日志" : text;
        if (!TextUtils.equals(logView.getText(), display)) {
            logView.setText(display);
        }
        if (scrollToLatest) {
            // 等文本重新排版后再定位，刷新时即使内容相同也回到末尾。
            OneShotPreDrawListener.add(logScroll, () -> logScroll.scrollTo(0, logView.getHeight()));
            logScroll.invalidate();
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

}

/* SPDX-License-Identifier: Apache-2.0 */
package com.aura.island;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.LinkedHashMap;

/** Privileged calibration UI styled to match system Settings with cutout-safe insets. */
public final class IslandCalibrationActivity extends Activity {

    private final LinkedHashMap<IslandCameraConfig.Key, EditText> fields = new LinkedHashMap<>();
    private Switch auto;
    private float density;
    private boolean isDark;
    private int colorBg;
    private int colorCard;
    private int colorInput;
    private int colorPrimaryText;
    private int colorSecondaryText;
    private int colorDivider;
    private int colorAccent;

    private int dp(float v) {
        return Math.round(v * density);
    }

    private int resolveAttrColor(int attr, int fallback) {
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(attr, tv, true)) {
            if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return tv.data;
            }
            if (tv.resourceId != 0) {
                try {
                    return getColor(tv.resourceId);
                } catch (Throwable ignored) {}
            }
        }
        return fallback;
    }

    private GradientDrawable roundBg(int color, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0f) {
            d.setStroke(dp(strokeDp), strokeColor);
        }
        return d;
    }

    @Override
    public void onCreate(Bundle state) {
        setTheme(android.R.style.Theme_DeviceDefault_Settings);
        super.onCreate(state);
        if (android.os.UserHandle.myUserId() != android.os.UserHandle.USER_SYSTEM) {
            finish();
            return;
        }
        density = getResources().getDisplayMetrics().density;
        isDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;

        colorBg = isDark ? 0xFF121316 : 0xFFF2F4F8;
        colorCard = isDark ? 0xFF1D1F24 : 0xFFFFFFFF;
        colorInput = isDark ? 0xFF2A2D34 : 0xFFF0F2F6;
        colorPrimaryText = isDark ? 0xFFE8EAED : 0xFF1A1C1E;
        colorSecondaryText = isDark ? 0xFF9AA0A6 : 0xFF5F6368;
        colorDivider = isDark ? 0xFF2C2F36 : 0xFFE6E8EC;
        colorAccent = resolveAttrColor(android.R.attr.colorAccent, isDark ? 0xFFA8C7FA : 0xFF1A73E8);

        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (getActionBar() != null) {
            getActionBar().hide();
        }

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorBg);

        final LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(10), dp(16), dp(10));

        final TextView backBtn = new TextView(this);
        backBtn.setText("←");
        backBtn.setTextSize(22f);
        backBtn.setTextColor(colorPrimaryText);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setPadding(dp(10), dp(6), dp(12), dp(6));
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn);

        final TextView title = new TextView(this);
        title.setText(R.string.island_camera_title);
        title.setTextSize(20f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setTextColor(colorPrimaryText);
        topBar.addView(title);
        root.addView(topBar);

        final ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        final TextView help = new TextView(this);
        help.setText(R.string.island_camera_help);
        help.setTextSize(13f);
        help.setLineSpacing(dp(2), 1.15f);
        help.setTextColor(colorSecondaryText);
        help.setBackground(roundBg(colorCard, 18f, 0, 0));
        help.setPadding(dp(16), dp(14), dp(16), dp(14));
        final LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        helpLp.bottomMargin = dp(14);
        body.addView(help, helpLp);

        final LinearLayout autoCard = makeCard();
        final LinearLayout autoRow = new LinearLayout(this);
        autoRow.setOrientation(LinearLayout.HORIZONTAL);
        autoRow.setGravity(Gravity.CENTER_VERTICAL);
        autoRow.setPadding(dp(16), dp(14), dp(16), dp(14));
        final TextView autoTitle = new TextView(this);
        autoTitle.setText(R.string.island_camera_auto_label);
        autoTitle.setTextSize(15f);
        autoTitle.setTextColor(colorPrimaryText);
        autoRow.addView(autoTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        auto = new Switch(this);
        autoRow.addView(auto);
        autoCard.addView(autoRow);
        body.addView(autoCard);

        addGroup(body, "挖孔与摄像头基准", 0, 6);
        addGroup(body, "收起胶囊排版与偏移", 6, 12);
        addGroup(body, "展开卡片尺寸与边距", 12, IslandCameraConfig.KEYS.length);

        final LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setPadding(dp(16), dp(12), dp(16), dp(14));
        footer.setBackgroundColor(colorBg);

        final Button reset = new Button(this);
        reset.setText(R.string.island_camera_reset);
        reset.setTextSize(14f);
        reset.setAllCaps(false);
        reset.setTextColor(colorPrimaryText);
        reset.setBackground(roundBg(colorCard, 24f, colorDivider, 1f));
        reset.setOnClickListener(v -> {
            Settings.Global.putString(getContentResolver(), IslandCameraConfig.SETTING, null);
            load();
            Toast.makeText(this, "已恢复默认参数", Toast.LENGTH_SHORT).show();
        });
        final LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        resetLp.rightMargin = dp(10);
        footer.addView(reset, resetLp);

        final Button apply = new Button(this);
        apply.setText(R.string.island_camera_apply);
        apply.setTextSize(14f);
        apply.setAllCaps(false);
        apply.setTypeface(Typeface.DEFAULT_BOLD);
        apply.setTextColor(isDark ? 0xFF001D35 : Color.WHITE);
        apply.setBackground(roundBg(colorAccent, 24f, 0, 0));
        apply.setOnClickListener(v -> save());
        footer.addView(apply, new LinearLayout.LayoutParams(0, dp(46), 1.4f));

        root.addView(footer);
        setContentView(root);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            final android.graphics.Insets sys = insets.getInsets(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
            final android.graphics.Insets nav = insets.getInsets(WindowInsets.Type.navigationBars());
            topBar.setPadding(dp(12), Math.max(sys.top, dp(36)) + dp(8), dp(16), dp(10));
            footer.setPadding(dp(16), dp(10), dp(16), Math.max(nav.bottom, dp(12)) + dp(8));
            return insets;
        });

        load();
    }

    private LinearLayout makeCard() {
        final LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(colorCard, 20f, 0, 0));
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private void addGroup(LinearLayout parent, String groupTitle, int start, int end) {
        final TextView header = new TextView(this);
        header.setText(groupTitle);
        header.setTextSize(13f);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        header.setTextColor(colorAccent);
        header.setPadding(dp(8), dp(6), dp(8), dp(8));
        parent.addView(header);

        final LinearLayout card = makeCard();
        for (int i = start; i < end && i < IslandCameraConfig.KEYS.length; i++) {
            final IslandCameraConfig.Key key = IslandCameraConfig.KEYS[i];
            if (i > start) {
                final View div = new View(this);
                div.setBackgroundColor(colorDivider);
                final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1);
                dlp.leftMargin = dp(16);
                dlp.rightMargin = dp(16);
                card.addView(div, dlp);
            }
            final LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(11), dp(14), dp(11));

            final LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            final TextView label = new TextView(this);
            label.setText(key.label);
            label.setTextSize(14.5f);
            label.setTextColor(colorPrimaryText);
            textCol.addView(label);

            final TextView range = new TextView(this);
            range.setText("范围 " + formatNum(key.min) + " ~ " + formatNum(key.max));
            range.setTextSize(11.5f);
            range.setTextColor(colorSecondaryText);
            textCol.addView(range);
            row.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            final EditText field = new EditText(this);
            field.setSingleLine(true);
            field.setGravity(Gravity.CENTER);
            field.setTextSize(14f);
            field.setTextColor(colorPrimaryText);
            field.setBackground(roundBg(colorInput, 12f, 0, 0));
            field.setPadding(dp(10), dp(8), dp(10), dp(8));
            field.setInputType(InputType.TYPE_CLASS_NUMBER
                    | InputType.TYPE_NUMBER_FLAG_DECIMAL
                    | InputType.TYPE_NUMBER_FLAG_SIGNED);
            final LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(84), dp(38));
            flp.leftMargin = dp(10);
            row.addView(field, flp);

            card.addView(row);
            fields.put(key, field);
        }
        parent.addView(card);
    }

    private static String formatNum(float v) {
        return v == (long) v ? String.valueOf((long) v) : String.valueOf(v);
    }

    private void load() {
        JSONObject object = IslandCameraConfig.read(this);
        auto.setChecked(IslandCameraConfig.auto(this, object));
        fields.forEach((key, field) ->
                field.setText(formatNum(IslandCameraConfig.value(this, object, key.name))));
    }

    private void save() {
        JSONObject object = new JSONObject();
        try {
            object.put("version", 1);
            object.put("auto_cutout", auto.isChecked());
            for (var entry : fields.entrySet()) {
                float value = Float.parseFloat(entry.getValue().getText().toString().trim());
                var key = entry.getKey();
                if (!Float.isFinite(value) || value < key.min || value > key.max) {
                    throw new IllegalArgumentException(key.name);
                }
                if (key.name.equals("cutout_index") && value != Math.round(value)) {
                    throw new IllegalArgumentException(key.name);
                }
                object.put(key.name, value);
            }
            if (!Settings.Global.putString(getContentResolver(), IslandCameraConfig.SETTING, object.toString())) {
                throw new IllegalStateException();
            }
            Toast.makeText(this, R.string.island_camera_saved, Toast.LENGTH_SHORT).show();
        } catch (org.json.JSONException | IllegalArgumentException | IllegalStateException e) {
            Toast.makeText(this, R.string.island_camera_invalid, Toast.LENGTH_LONG).show();
        }
    }
}

package com.yaling.yuyi.phone;

import android.app.Activity;
import android.os.Bundle;

/**
 * Standalone wrapper activity around SettingsView (kept for direct Intent compatibility).
 */
public class SettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppleTheme theme = AppleTheme.resolve(this);
        setContentView(new SettingsView(this, theme, new SettingsView.Callbacks() {
            @Override
            public void onThemeChanged() {
                recreate();
            }

            @Override
            public void onSaved() {
                finish();
            }
        }));
        theme.applySystemBars(this);
    }
}

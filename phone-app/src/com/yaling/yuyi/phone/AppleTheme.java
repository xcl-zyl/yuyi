package com.yaling.yuyi.phone;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;

/**
 * Authentic Apple iOS 18 HIG color tokens supporting both Light & Dark appearances.
 */
public final class AppleTheme {

    public final boolean isDark;

    // Backgrounds & surfaces
    public final int bgGrouped;
    public final int surface;
    public final int surfaceElevated;
    public final int fillTertiary;
    public final int barBg;
    public final int separator;
    public final int cardBorder;

    // Typography
    public final int labelPrimary;
    public final int labelSecondary;
    public final int labelTertiary;

    // System accents
    public final int blue;
    public final int blueSoftBg;
    public final int red;
    public final int redSoftBg;
    public final int green;
    public final int greenSoftBg;
    public final int orange;
    public final int orangeSoftBg;
    public final int purple;
    public final int purpleSoftBg;

    // Chart specific
    public final int chartTrack;
    public final int chartGrid;

    private AppleTheme(boolean dark) {
        this.isDark = dark;
        if (dark) {
            bgGrouped = 0xFF000000;
            surface = 0xFF1C1C1E;
            surfaceElevated = 0xFF2C2C2E;
            fillTertiary = 0xFF2C2C2E;
            barBg = 0xFF141416;
            separator = 0x3A545458;
            cardBorder = 0x1EFFFFFF;

            labelPrimary = 0xFFFFFFFF;
            labelSecondary = 0xFF98989F;
            labelTertiary = 0xFF636366;

            blue = 0xFF0A84FF;
            blueSoftBg = 0x260A84FF;
            red = 0xFFFF453A;
            redSoftBg = 0x26FF453A;
            green = 0xFF30D158;
            greenSoftBg = 0x2430D158;
            orange = 0xFFFF9F0A;
            orangeSoftBg = 0x26FF9F0A;
            purple = 0xFFBF5AF2;
            purpleSoftBg = 0x26BF5AF2;

            chartTrack = 0xFF262629;
            chartGrid = 0x26FFFFFF;
        } else {
            bgGrouped = 0xFFF2F2F7;
            surface = 0xFFFFFFFF;
            surfaceElevated = 0xFFFFFFFF;
            fillTertiary = 0xFFEEEEF0;
            barBg = 0xFFF9F9FB;
            separator = 0x243C3C43;
            cardBorder = 0x12000000;

            labelPrimary = 0xFF000000;
            labelSecondary = 0xFF6C6C70;
            labelTertiary = 0xFFAEAEB2;

            blue = 0xFF007AFF;
            blueSoftBg = 0x18007AFF;
            red = 0xFFFF3B30;
            redSoftBg = 0x18FF3B30;
            green = 0xFF34C759;
            greenSoftBg = 0x1834C759;
            orange = 0xFFFF9500;
            orangeSoftBg = 0x18FF9500;
            purple = 0xFFAF52DE;
            purpleSoftBg = 0x18AF52DE;

            chartTrack = 0xFFE5E5EA;
            chartGrid = 0x18000000;
        }
    }

    public static AppleTheme resolve(Context ctx) {
        PhonePrefs prefs = new PhonePrefs(ctx);
        String mode = prefs.getThemeMode();
        boolean dark;
        if (PhonePrefs.THEME_DARK.equals(mode)) {
            dark = true;
        } else if (PhonePrefs.THEME_LIGHT.equals(mode)) {
            dark = false;
        } else {
            int nightFlags = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            dark = (nightFlags == Configuration.UI_MODE_NIGHT_YES);
        }
        return new AppleTheme(dark);
    }

    public void applySystemBars(Activity activity) {
        Window win = activity.getWindow();
        if (win == null) return;
        try {
            // Ensure DecorView exists before touching window bars or InsetsController
            View decor = win.getDecorView();
            win.setStatusBarColor(bgGrouped);
            win.setNavigationBarColor(barBg);
            if (decor == null) return;
            decor.post(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        WindowInsetsController ctrl = win.getInsetsController();
                        if (ctrl != null) {
                            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                            ctrl.setSystemBarsAppearance(isDark ? 0 : mask, mask);
                            return;
                        }
                    }
                    int flags = decor.getSystemUiVisibility();
                    if (isDark) {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        if (Build.VERSION.SDK_INT >= 26) flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    } else {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public int categoryAccent(String category) {
        if ("工作".equals(category) || "会议".equals(category)) return blue;
        if ("沟通".equals(category)) return purple;
        if ("学习".equals(category) || "想法".equals(category)) return orange;
        return green;
    }

    public int categorySoftBg(String category) {
        if ("工作".equals(category) || "会议".equals(category)) return blueSoftBg;
        if ("沟通".equals(category)) return purpleSoftBg;
        if ("学习".equals(category) || "想法".equals(category)) return orangeSoftBg;
        return greenSoftBg;
    }
}

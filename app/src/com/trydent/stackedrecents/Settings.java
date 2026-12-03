package com.trydent.stackedrecents;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Layout settings, kept in the launcher's device-protected prefs (com.trydent.stackedrecents.xml).
 * Changed at runtime by a broadcast from root/shell, see {@link StackHooks}.
 */
final class Settings {
    static final String PREFS = "com.trydent.stackedrecents";
    static final float DEFAULT_SCALE = 1f;
    static final float DEFAULT_STEP = 0.82f;
    static final float DEFAULT_PEEK = 0.22f;
    static final float DEFAULT_SHRINK = 0.042f;

    private SharedPreferences prefs;

    /** Off switch; when false the launcher behaves as stock. */
    volatile boolean enabled = true;
    /** Card size as a fraction of the stock card size (0.4 - 1). */
    volatile float scale = DEFAULT_SCALE;
    /**
     * Distance from the front card to the newer card on its right, as a fraction of the card width
     * (0.3 - 1.2). This is also how far you swipe to move one card.
     */
    volatile float step = DEFAULT_STEP;
    /** How much of the first older card shows to the left of the front card, fraction of card width. */
    volatile float peek = DEFAULT_PEEK;
    /** How much smaller the first older card is (the ones behind it shrink a little more). */
    volatile float shrink = DEFAULT_SHRINK;
    /** Opening Overview from an app puts the previous app in front (OnePlus behaviour). */
    volatile boolean focusPrevious = true;
    /** OnePlus-style card header: icon at the card's left edge, no chevron, front card's app name. */
    volatile boolean header = true;
    /** RAM readout under the cards (OnePlus style). */
    volatile boolean ram = true;
    /** Actions-bar lock button opens App info; the card menu's App info entry becomes Lock/Unlock. */
    volatile boolean swapLock = true;

    synchronized void load(Context context) {
        if (prefs != null) return;
        prefs = context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        enabled = prefs.getBoolean("enabled", true);
        scale = clamp(prefs.getFloat("scale", DEFAULT_SCALE), 0.4f, 1f, DEFAULT_SCALE);
        step = clamp(prefs.getFloat("step", DEFAULT_STEP), 0.3f, 1.2f, DEFAULT_STEP);
        peek = clamp(prefs.getFloat("peek", DEFAULT_PEEK), 0f, 0.8f, DEFAULT_PEEK);
        shrink = clamp(prefs.getFloat("shrink", DEFAULT_SHRINK), 0f, 0.3f, DEFAULT_SHRINK);
        focusPrevious = prefs.getBoolean("focus_previous", true);
        header = prefs.getBoolean("header", true);
        ram = prefs.getBoolean("ram", true);
        swapLock = prefs.getBoolean("swap_lock", true);
    }

    synchronized void save() {
        if (prefs == null) return;
        prefs.edit().putBoolean("enabled", enabled).putFloat("scale", scale).putFloat("step", step)
                .putFloat("peek", peek).putFloat("shrink", shrink).putBoolean("focus_previous", focusPrevious)
                .putBoolean("header", header).putBoolean("ram", ram).putBoolean("swap_lock", swapLock).apply();
    }

    void reset() {
        enabled = true;
        scale = DEFAULT_SCALE;
        step = DEFAULT_STEP;
        peek = DEFAULT_PEEK;
        shrink = DEFAULT_SHRINK;
        focusPrevious = true;
        header = true;
        ram = true;
        swapLock = true;
    }

    static float clamp(float v, float min, float max, float def) {
        return Float.isNaN(v) ? def : Math.max(min, Math.min(max, v));
    }

    @Override
    public String toString() {
        return "enabled=" + enabled + " scale=" + scale + " step=" + step + " peek=" + peek + " shrink=" + shrink
                + " focusPrevious=" + focusPrevious + " header=" + header + " ram=" + ram + " swapLock=" + swapLock;
    }
}

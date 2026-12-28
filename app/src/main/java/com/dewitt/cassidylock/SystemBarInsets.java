package com.dewitt.cassidylock;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * v1.2.2: system-bar inset handling.
 *
 * targetSdk 35 draws edge-to-edge (mandatory on Android 15+), and none of
 * the layouts declared fitsSystemWindows, so bottom-anchored content slid
 * under the navigation bar and collided with the phone's own buttons —
 * Chris's device video of v1.2.1 showed Settings' "Change password"
 * button, the main screen's Pause button / "Settings" link, and the crash
 * screen's buttons all cut off at the bottom, on gesture nav and
 * three-button nav alike.
 *
 * Fix: right after setContentView, add the system-bar insets (status bar
 * + navigation bar) to the layout root's own padding, preserving the
 * padding the layout declared. For the ScrollView screens (Main,
 * Settings, Gate) the root IS the scroll container, so the inset becomes
 * scroll padding: content can always be scrolled fully clear of the
 * navigation bar instead of coming to rest underneath it. The listener
 * captures the layout's original padding once and re-applies
 * idempotently, so rotations and inset changes stay correct. Only the
 * systemBars type is consumed; IME dispatch is untouched.
 */
public final class SystemBarInsets {

    private SystemBarInsets() {
    }

    /** Adds system-bar insets as extra padding on the activity's layout root. */
    public static void applyToContentRoot(Activity activity) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) return;
        applyTo(content.getChildAt(0));
    }

    public static void applyTo(final View view) {
        final int baseLeft = view.getPaddingLeft();
        final int baseTop = view.getPaddingTop();
        final int baseRight = view.getPaddingRight();
        final int baseBottom = view.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(baseLeft + bars.left, baseTop + bars.top,
                    baseRight + bars.right, baseBottom + bars.bottom);
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(view);
    }
}

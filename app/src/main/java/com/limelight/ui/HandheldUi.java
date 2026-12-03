package com.limelight.ui;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.limelight.R;

/**
 * Artemis Handheld: controller-first helpers for the menu screens (host list, game grid).
 */
public final class HandheldUi {
    private HandheldUi() {}

    /** X or Y on the pad opens the options menu of the selected tile (long-press for thumbs). */
    public static void attachGridShortcuts(final AbsListView grid) {
        grid.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_BUTTON_X && keyCode != KeyEvent.KEYCODE_BUTTON_Y) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_UP
                    && grid.getSelectedItemPosition() != AdapterView.INVALID_POSITION) {
                // Open it for the selected tile: showContextMenuForChild builds the
                // AdapterContextMenuInfo (position/id) that onCreateContextMenu reads; plain
                // showContextMenu() passes none and the menus crashed on it.
                View selected = grid.getSelectedView();
                if (selected != null) {
                    grid.showContextMenuForChild(selected);
                }
            }
            // Consume both down and up so the key doesn't also move focus.
            return true;
        });
    }

    /**
     * Sets the hint bar labels. primaryLabel is what A does here; showBack hides the B hint on the
     * top-level screen, where B leaves the app.
     */
    public static void setHints(Activity activity, int primaryLabel, boolean showBack) {
        TextView primary = activity.findViewById(R.id.hhHintA);
        if (primary != null) {
            primary.setText(primaryLabel);
        }
        int backVisibility = showBack ? View.VISIBLE : View.GONE;
        View glyphB = activity.findViewById(R.id.hhGlyphB);
        View hintB = activity.findViewById(R.id.hhHintB);
        if (glyphB != null) glyphB.setVisibility(backVisibility);
        if (hintB != null) hintB.setVisibility(backVisibility);

        // The menus draw under the system bars (UiHelper.notifyNewRootView only pads for tappable
        // insets, which are 0 in gesture navigation). Keep the hint bar above the gesture handle.
        final View hints = activity.findViewById(R.id.hhHints);
        if (hints != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            final int baseBottom = hints.getPaddingBottom();
            hints.setOnApplyWindowInsetsListener((v, insets) -> {
                int navBottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), baseBottom + navBottom);
                return insets;
            });
            hints.requestApplyInsets();
        }
    }

    /**
     * Pads a screen's root by the system bars, so bottom-anchored controls (such as a FAB) are not
     * drawn under the gesture handle on edge-to-edge windows.
     */
    public static void padForSystemBars(final View root) {
        if (root == null || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return;
        }
        final int l = root.getPaddingLeft(), t = root.getPaddingTop(), r = root.getPaddingRight(), b = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            v.setPadding(l + bars.left, t + bars.top, r + bars.right, b + bars.bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    /**
     * Dims a menu screen after a period without input. AMOLED panels on handhelds burn in on static
     * menus; the screen comes back on the next input, and that input is swallowed so it doesn't also
     * act on what was hidden.
     */
    public static final class IdleDimmer {
        private static final long IDLE_MS = 90_000;
        private static final float DIM_ALPHA = 0.75f;

        private final Handler handler = new Handler(Looper.getMainLooper());
        private final View veil;
        private boolean dimmed;
        private long wokeAtMs;

        private final Runnable dimRunnable = new Runnable() {
            @Override
            public void run() {
                dimmed = true;
                veil.setVisibility(View.VISIBLE);
                veil.animate().alpha(DIM_ALPHA).setDuration(1200).start();
            }
        };

        public IdleDimmer(Activity activity) {
            ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
            veil = new View(activity);
            veil.setBackgroundColor(Color.BLACK);
            veil.setAlpha(0f);
            veil.setVisibility(View.GONE);
            veil.setClickable(false);
            veil.setFocusable(false);
            veil.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            decor.addView(veil, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        /**
         * Call on every input event. Returns true if the event only woke the screen and should be
         * consumed.
         */
        public boolean onUserInput() {
            handler.removeCallbacks(dimRunnable);
            handler.postDelayed(dimRunnable, IDLE_MS);
            long now = android.os.SystemClock.uptimeMillis();
            if (!dimmed) {
                // Also swallow the rest of the waking press or touch (its up/move events).
                return now - wokeAtMs < 300;
            }
            dimmed = false;
            wokeAtMs = now;
            veil.animate().cancel();
            veil.animate().alpha(0f).setDuration(150)
                    .withEndAction(() -> veil.setVisibility(View.GONE)).start();
            return true;
        }

        public void start() {
            onUserInput();
        }

        public void stop() {
            handler.removeCallbacks(dimRunnable);
            dimmed = false;
            veil.animate().cancel();
            veil.setAlpha(0f);
            veil.setVisibility(View.GONE);
        }
    }
}

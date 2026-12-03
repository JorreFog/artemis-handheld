package com.limelight.ui;

import android.annotation.SuppressLint;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.core.content.res.ResourcesCompat;

import com.limelight.LimeLog;
import com.limelight.R;

/**
 * Artemis Handheld: the second screen of a two-screen handheld (AYN Thor) while streaming.
 * A Presentation on the other built-in display: live stream stats, a touchpad, or both.
 *
 * The window is never focusable, so the controller and keys keep going to the stream on the main
 * display. OLED care: pure black, dim text, and the stats block drifts a few pixels every minute.
 */
public final class BottomScreen {
    public static final String MODE_OFF = "off";
    public static final String MODE_STATS = "stats";
    public static final String MODE_TOUCHPAD = "touchpad";
    public static final String MODE_BOTH = "both";

    private final Panel panel;

    private BottomScreen(Panel panel) {
        this.panel = panel;
    }

    /** The other display to use, or null (single-screen device, or only private displays). */
    public static Display findSecondDisplay(Context context, Display streamDisplay) {
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        if (dm == null) return null;
        int streamId = streamDisplay != null ? streamDisplay.getDisplayId() : Display.DEFAULT_DISPLAY;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() == streamId) continue;
            if ((d.getFlags() & Display.FLAG_PRIVATE) != 0) continue;
            if (d.getState() == Display.STATE_OFF) continue;
            return d;
        }
        return null;
    }

    /** Shows the bottom screen if the mode asks for it and there is a second display; else null. */
    public static BottomScreen show(Context context, Display streamDisplay, String mode, TouchpadGestures.Mouse mouse) {
        if (mode == null || MODE_OFF.equals(mode)) return null;
        Display second = findSecondDisplay(context, streamDisplay);
        if (second == null) return null;
        boolean stats = MODE_STATS.equals(mode) || MODE_BOTH.equals(mode);
        boolean touchpad = MODE_TOUCHPAD.equals(mode) || MODE_BOTH.equals(mode);
        try {
            Panel p = new Panel(context, second, stats, touchpad, mouse);
            p.show();
            LimeLog.info("Bottom screen on display " + second.getDisplayId() + " (" + second.getName() + "), mode " + mode);
            return new BottomScreen(p);
        } catch (RuntimeException e) {
            // e.g. WindowManager.InvalidDisplayException if the display went away
            LimeLog.warning("Bottom screen not shown: " + e);
            return null;
        }
    }

    /** Stream stats (called about once a second from the renderer). */
    public void setStats(String text) {
        panel.setStats(text);
    }

    public void dismiss() {
        panel.cancelGestures();
        panel.dismiss();
    }

    private static final class Panel extends Presentation {
        private final boolean stats, touchpad;
        private final TouchpadGestures.Mouse mouse;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private TextView statsView;
        private TextView hintView;
        private TouchpadGestures gestures;
        private int drift;

        private final Runnable driftRunnable = new Runnable() {
            @Override
            public void run() {
                if (statsView != null) {
                    // Move by a few px in a small square every minute (OLED burn-in)
                    drift = (drift + 1) % 4;
                    float step = dp(6);
                    statsView.setTranslationX((drift == 1 || drift == 2) ? step : 0);
                    statsView.setTranslationY((drift >= 2) ? step : 0);
                }
                handler.postDelayed(this, 60_000);
            }
        };

        Panel(Context outer, Display display, boolean stats, boolean touchpad, TouchpadGestures.Mouse mouse) {
            super(outer, display);
            this.stats = stats;
            this.touchpad = touchpad;
            this.mouse = mouse;
        }

        private float dp(float v) {
            return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getContext().getResources().getDisplayMetrics());
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        protected void onCreate(android.os.Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            // Never take focus from the stream's window on the main display
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            Context c = getContext();
            FrameLayout root = new FrameLayout(c);
            root.setBackgroundColor(Color.BLACK);
            android.graphics.Typeface font = null;
            try {
                font = ResourcesCompat.getFont(c, R.font.atkinson);
            } catch (RuntimeException ignored) {
            }

            if (touchpad) {
                hintView = new TextView(c);
                hintView.setText(R.string.hh_bottom_touchpad_hint);
                hintView.setTextColor(c.getColor(R.color.hh_dust));
                hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                if (font != null) hintView.setTypeface(font);
                hintView.setGravity(Gravity.CENTER);
                root.addView(hintView, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                // Fade the hint after a while: nothing static stays lit on the OLED
                hintView.animate().alpha(0f).setStartDelay(6000).setDuration(1500).start();

                gestures = new TouchpadGestures(mouse, dp(10), 1.6f);
                root.setOnTouchListener((v, e) -> onTouch(e));
            }

            if (stats) {
                statsView = new TextView(c);
                statsView.setTextColor(c.getColor(R.color.hh_dust));
                statsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                statsView.setLineSpacing(0, 1.2f);
                if (font != null) statsView.setTypeface(font);
                int pad = (int) dp(20);
                statsView.setPadding(pad, pad, pad, pad);
                statsView.setText(R.string.hh_bottom_waiting);
                root.addView(statsView, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.START));
                handler.postDelayed(driftRunnable, 60_000);
            }
            setContentView(root);
        }

        private boolean onTouch(MotionEvent e) {
            TouchpadGestures g = gestures;
            if (g == null) return false;
            int n = e.getPointerCount();
            float cx = 0, cy = 0;
            int counted = 0;
            int lifting = e.getActionMasked() == MotionEvent.ACTION_POINTER_UP ? e.getActionIndex() : -1;
            for (int i = 0; i < n; i++) {
                if (i == lifting) continue;
                cx += e.getX(i);
                cy += e.getY(i);
                counted++;
            }
            if (counted > 0) {
                cx /= counted;
                cy /= counted;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (hintView != null) {
                        hintView.animate().cancel();
                        hintView.setAlpha(0f);
                    }
                    g.down(cx, cy, e.getEventTime());
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    g.pointerDown(n, cx, cy);
                    break;
                case MotionEvent.ACTION_MOVE:
                    g.move(n, cx, cy);
                    break;
                case MotionEvent.ACTION_POINTER_UP:
                    g.pointerUp(cx, cy);
                    break;
                case MotionEvent.ACTION_UP:
                    g.up(e.getEventTime());
                    break;
                case MotionEvent.ACTION_CANCEL:
                    g.cancel();
                    break;
                default:
                    break;
            }
            return true;
        }

        void setStats(final String text) {
            handler.post(() -> {
                if (statsView != null) statsView.setText(text);
            });
        }

        void cancelGestures() {
            handler.removeCallbacksAndMessages(null);
            if (gestures != null) gestures.cancel();
        }
    }
}

package com.limelight.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.limelight.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Renders the Artemis Handheld menu screens to PNGs (app/build/hh-previews) so the design can be
 * reviewed without a device. All content is synthetic.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 33, qualifiers = "w960dp-h540dp-land-xhdpi")
public class HandheldPreviewTest {
    private static final int W = 1920, H = 1080;

    private Context themed() {
        Context base = ApplicationProvider.getApplicationContext();
        return new androidx.appcompat.view.ContextThemeWrapper(base, R.style.AppTheme);
    }

    @Test
    public void hostList() throws Exception {
        Context ctx = themed();
        LayoutInflater inf = LayoutInflater.from(ctx);
        View root = inf.inflate(R.layout.activity_pc_view, null);
        root.findViewById(R.id.no_pc_found_layout).setVisibility(View.GONE);
        ((com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton)
                root.findViewById(R.id.profilesButton)).shrink();
        ((TextView) root.findViewById(R.id.hhHintA)).setText(R.string.hh_hint_open);
        root.findViewById(R.id.hhGlyphB).setVisibility(View.GONE);
        root.findViewById(R.id.hhHintB).setVisibility(View.GONE);

        ViewGroup container = root.findViewById(R.id.pcFragmentContainer);
        GridLayout grid = new GridLayout(ctx);
        grid.setColumnCount(3);
        String[] names = {"Desktop", "Living room", "Laptop"};
        int[] status = {R.string.hh_status_ready, R.string.hh_status_pair, R.string.hh_status_offline};
        int[] colors = {R.color.hh_ready, R.color.hh_attention, R.color.hh_dust};
        for (int i = 0; i < names.length; i++) {
            View tile = inf.inflate(R.layout.pc_grid_item, grid, false);
            ((ImageView) tile.findViewById(R.id.grid_image)).setImageResource(R.drawable.ic_computer);
            tile.findViewById(R.id.grid_image).setAlpha(i == 2 ? 0.4f : 1f);
            tile.findViewById(R.id.grid_spinner).setVisibility(View.INVISIBLE);
            tile.findViewById(R.id.grid_overlay).setVisibility(View.GONE);
            ((TextView) tile.findViewById(R.id.grid_text)).setText(names[i]);
            ((TextView) tile.findViewById(R.id.grid_status)).setText(status[i]);
            tile.findViewById(R.id.grid_status_dot).getBackground().mutate()
                    .setTint(ctx.getColor(colors[i]));
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = (int) (300 * ctx.getResources().getDisplayMetrics().density);
            tile.setLayoutParams(lp);
            if (i == 0) tile.setSelected(true);
            grid.addView(tile);
        }
        container.addView(grid);
        save(root, "host-list.png");
    }

    @Test
    public void emptyHostList() throws Exception {
        View root = LayoutInflater.from(themed()).inflate(R.layout.activity_pc_view, null);
        root.findViewById(R.id.hhGlyphB).setVisibility(View.GONE);
        root.findViewById(R.id.hhHintB).setVisibility(View.GONE);
        save(root, "host-list-empty.png");
    }

    @Test
    public void gameGrid() throws Exception {
        Context ctx = themed();
        LayoutInflater inf = LayoutInflater.from(ctx);
        View root = inf.inflate(R.layout.activity_app_view, null);
        ((TextView) root.findViewById(R.id.appListText)).setText("Desktop");
        ((TextView) root.findViewById(R.id.hhHintA)).setText(R.string.hh_hint_play);

        ViewGroup container = root.findViewById(R.id.appFragmentContainer);
        LinearLayout row = new LinearLayout(ctx);
        row.setPadding(24, 0, 0, 0);
        String[] titles = {"Desktop", "Steam Big Picture", "Orbital Courier", "Low Tide", "Cinder Road", "A very long game title that wraps"};
        int[][] hues = {{0xFF1E2A44, 0xFF0B1020}, {0xFF16324F, 0xFF0A1622}, {0xFF4A2340, 0xFF120A16},
                {0xFF1F4A43, 0xFF0A1A18}, {0xFF5A3A1A, 0xFF1A1008}, {0xFF2D2D52, 0xFF0D0D1C}};
        for (int i = 0; i < titles.length; i++) {
            View tile = inf.inflate(R.layout.app_grid_item, row, false);
            ImageView img = tile.findViewById(R.id.grid_image);
            img.setImageBitmap(poster(hues[i][0], hues[i][1]));
            tile.findViewById(R.id.grid_text).setVisibility(View.GONE);
            tile.findViewById(R.id.grid_overlay).setVisibility(View.GONE);
            ((TextView) tile.findViewById(R.id.hh_title)).setText(titles[i]);
            tile.findViewById(R.id.hh_running).setVisibility(i == 2 ? View.VISIBLE : View.GONE);
            if (i == 1) tile.setSelected(true);
            row.addView(tile);
        }
        container.addView(row);
        save(root, "game-grid.png");
    }

    private static Bitmap poster(int top, int bottom) {
        Bitmap b = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint();
        p.setShader(new LinearGradient(0, 0, 0, 400, top, bottom, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 300, 400, p);
        Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        disc.setColor(Color.argb(60, 255, 255, 255));
        c.drawCircle(210, 120, 70, disc);
        return b;
    }

    private static void save(View root, String name) throws Exception {
        root.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, W, H);
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.BLACK);
        root.draw(canvas);
        File dir = new File("build/hh-previews");
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}

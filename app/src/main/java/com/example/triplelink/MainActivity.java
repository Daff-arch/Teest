package com.example.triplelink;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.widget.*;
import java.io.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("triplelink"); }

    private native boolean start(String path);
    private native void stop();
    private native void pause(boolean value);
    private native void keys(int player, int keys);
    private native int draw(Bitmap bitmap, int player);

    private Bitmap bitmap;
    private ImageView screen;
    private Button view;
    private int player, held, lastFrames;
    private long since;
    private boolean visible;

    private final Choreographer.FrameCallback tick = new Choreographer.FrameCallback() {
        public void doFrame(long time) {
            if (!visible) return;
            int frames = draw(bitmap, player);
            screen.invalidate();
            if (time - since >= 1e9) {
                long fps = Math.round((frames - lastFrames) * 1e9 / (time - since));
                view.setText("Player " + (player + 1) + " (" + Math.max(0, fps) + " fps) - tap to switch");
                lastFrames = frames;
                since = time;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        bitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        Button open = new Button(this);
        open.setText("Open game");
        open.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, 1);
        });
        root.addView(open);

        view = new Button(this);
        view.setText("Player 1 - tap to switch");
        view.setOnClickListener(v -> {
            player = (player + 1) % 3;
            held = 0;
            keys(player, 0);
            lastFrames = draw(bitmap, player);
            since = System.nanoTime();
            view.setText("Player " + (player + 1) + " - tap to switch");
        });
        root.addView(view);

        screen = new ImageView(this);
        BitmapDrawable picture = new BitmapDrawable(getResources(), bitmap);
        picture.setFilterBitmap(false);
        screen.setImageDrawable(picture);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(screen, new LinearLayout.LayoutParams(-1, 0, 1));

        row(root, new String[]{"L", "R"}, new int[]{9, 8});
        row(root, new String[]{"UP", "A"}, new int[]{6, 0});
        row(root, new String[]{"LEFT", "RIGHT"}, new int[]{5, 4});
        row(root, new String[]{"DOWN", "B"}, new int[]{7, 1});
        row(root, new String[]{"SELECT", "START"}, new int[]{2, 3});
        setContentView(root);
    }

    private void row(LinearLayout root, String[] names, int[] bits) {
        LinearLayout line = new LinearLayout(this);
        for (int n = 0; n < names.length; n++) {
            final int mask = 1 << bits[n];
            Button b = new Button(this);
            b.setText(names[n]);
            b.setOnTouchListener((v, e) -> {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) held |= mask;
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) held &= ~mask;
                keys(player, held);
                return true;
            });
            line.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(line);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        stop();
        File file = new File(getFilesDir(), "game.gba");
        try (InputStream in = getContentResolver().openInputStream(data.getData());
             OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[65536];
            int size;
            while ((size = in.read(buffer)) > 0) out.write(buffer, 0, size);
        } catch (IOException e) {
            Toast.makeText(this, "Could not read file", Toast.LENGTH_LONG).show();
            return;
        }
        if (!start(file.getPath())) {
            Toast.makeText(this, "Could not load game", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        pause(false);
        Choreographer.getInstance().postFrameCallback(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
        pause(true);
        held = 0;
        keys(player, 0);
        Choreographer.getInstance().removeFrameCallback(tick);
    }

    @Override
    protected void onDestroy() {
        stop();
        super.onDestroy();
    }
}

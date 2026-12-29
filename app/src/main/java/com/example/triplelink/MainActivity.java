package com.example.triplelink;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.view.MotionEvent;
import android.widget.*;
import java.io.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("triplelink"); }

    private native boolean load(String path);
    private native void frame(Bitmap bitmap, int keys);
    private native float bench(String path);
    private final Handler handler = new Handler();
    private Bitmap bitmap;
    private ImageView screen;
    private int keys;
    private boolean running;

    private long last, since;
    private double due, cost;
    private int count;

    private final android.view.Choreographer.FrameCallback tick =
            new android.view.Choreographer.FrameCallback() {
        public void doFrame(long time) {
            if (!running) return;
            if (last != 0) {
                due += (time - last) * 59.73 / 1e9;
            } else {
                since = time;
                count = 0;
                cost = 0;
            }
            last = time;
            int n = 0;
            while (due >= 0.5 && n < 2) {
                long start = System.nanoTime();
                frame(bitmap, keys);
                cost += System.nanoTime() - start;
                due -= 1;
                count++;
                n++;
            }
            if (due >= 0.5) due = 0;
            if (n > 0) screen.invalidate();
            if (time - since >= 5e9 && count > 0) {
                Toast.makeText(MainActivity.this, String.format("%.0f fps, %.1f ms",
                        count * 1e9 / (time - since), cost / count / 1e6),
                        Toast.LENGTH_SHORT).show();
                since = time;
                count = 0;
                cost = 0;
            }
            android.view.Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private final Runnable loop = () -> {
        last = 0;
        due = 0;
        android.view.Choreographer.getInstance().removeFrameCallback(tick);
        android.view.Choreographer.getInstance().postFrameCallback(tick);
    };
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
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
        Button test = new Button(this);
        test.setText("3-game test");
        test.setOnClickListener(v -> {
            running = false;
            android.view.Choreographer.getInstance().removeFrameCallback(tick);
            keys = 0;
            open.setEnabled(false);
            test.setEnabled(false);
            test.setText("Testing, please wait...");
            String path = new File(getFilesDir(), "game.gba").getPath();
            new Thread(() -> {
                float ms = bench(path);
                runOnUiThread(() -> {
                    open.setEnabled(true);
                    test.setEnabled(true);
                    test.setText("3-game test");
                    new android.app.AlertDialog.Builder(this)
                            .setMessage(ms < 0 ? "Test failed. Open a game first."
                                    : String.format("3 games: %.1f ms per frame", ms))
                            .setPositiveButton("OK", null)
                            .show();
                    running = true;
                    handler.post(loop);
                });
            }).start();
        });
        root.addView(test);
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
                if (a == MotionEvent.ACTION_DOWN) keys |= mask;
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) keys &= ~mask;
                return true;
            });
            line.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(line);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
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
        if (!load(file.getPath())) {
            Toast.makeText(this, "Could not load game", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!running) { running = true; handler.post(loop); }
    }

    @Override
    protected void onPause() {
        super.onPause();
        running = false;
        handler.removeCallbacks(loop);
        keys = 0;
    }
}

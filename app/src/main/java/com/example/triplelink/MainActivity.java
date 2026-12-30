package com.example.triplelink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.*;
import android.graphics.drawable.BitmapDrawable;
import android.media.*;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

public class MainActivity extends Activity {
    static { System.loadLibrary("triplelink"); }

    private native boolean start(String path);
    private native void stop();
    private native void pause(boolean value);
    private native void keys(int player, int keys);
    private native int draw(Bitmap bitmap, int player);
    private native int audio(int player, short[] out);

    private static final int PORT = 5555, SIZE = 240 * 160 * 4;

    private Bitmap bitmap;
    private ImageView screen;
    private Pad pad;
    private volatile int player;
    private int held;
    private volatile boolean visible, loaded, joined, pending, alive = true;

    private ServerSocket server;
    private final Socket[] clients = new Socket[3];
    private Socket link;
    private DataOutputStream toHost;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final LinkedBlockingDeque<short[]> incoming = new LinkedBlockingDeque<>(8);

    private final Choreographer.FrameCallback tick = new Choreographer.FrameCallback() {
        public void doFrame(long time) {
            if (!visible) return;
            if (!joined) {
                draw(bitmap, player);
                screen.invalidate();
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        bitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        screen = new ImageView(this);
        BitmapDrawable picture = new BitmapDrawable(getResources(), bitmap);
        picture.setFilterBitmap(false);
        screen.setImageDrawable(picture);
        root.addView(screen);
        pad = new Pad(this);
        root.addView(pad);
        setContentView(root);
        new Thread(this::play).start();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
    }

    private void play() {
        int min = AudioTrack.getMinBufferSize(32768, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack(AudioManager.STREAM_MUSIC, 32768,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(min, 8192), AudioTrack.MODE_STREAM);
        track.play();
        short[] local = new short[2048];
        try {
            while (alive) {
                if (joined) {
                    short[] data = incoming.poll(20, TimeUnit.MILLISECONDS);
                    if (data != null && visible) track.write(data, 0, data.length);
                    continue;
                }
                int p = player;
                int n = visible && loaded && clients[p] == null ? audio(p, local) : 0;
                if (n > 0) track.write(local, 0, n);
                else Thread.sleep(5);
            }
        } catch (InterruptedException ignored) { }
        track.release();
    }

    private void press(int value) {
        if (value == held) return;
        held = value;
        if (!joined) {
            keys(player, value);
            return;
        }
        sender.execute(() -> {
            try {
                toHost.writeInt(value);
                toHost.flush();
            } catch (IOException ignored) { }
        });
    }

    private void menu() {
        press(0);
        String[] items = {"Open game", "Host", "Join", "Switch player"};
        new AlertDialog.Builder(this).setItems(items, (d, which) -> {
            if (which == 0) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, 1);
            } else if (which == 1) {
                host();
            } else if (which == 2) {
                askAddress();
            } else if (!joined) {
                player = (player + 1) % 3;
                pad.label = "MENU - P" + (player + 1);
                pad.invalidate();
            }
        }).show();
    }

    private class Pad extends View {
        String label = "MENU - P1";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float u, w, h, shoulder;

        Pad(Context context) { super(context); }

        @Override
        protected void onSizeChanged(int width, int height, int oldW, int oldH) {
            w = width;
            h = height;
            u = Math.min(w, h) / 10;
            boolean tall = h > w;
            shoulder = tall ? h - 6.8f * u : 1.5f * u;
            screen.post(() -> {
                screen.setPadding(0, tall ? (int) (1.4f * u) : 0, 0, 0);
                screen.setScaleType(tall ? ImageView.ScaleType.FIT_START
                        : ImageView.ScaleType.FIT_CENTER);
            });
        }

        private void circle(Canvas c, float x, float y, float r, String text) {
            paint.setColor(0x55FFFFFF);
            c.drawCircle(x, y, r, paint);
            write(c, x, y, text);
        }

        private void box(Canvas c, float x, float y, float halfW, float halfH, String text) {
            paint.setColor(0x55FFFFFF);
            c.drawRoundRect(x - halfW, y - halfH, x + halfW, y + halfH, halfH, halfH, paint);
            write(c, x, y, text);
        }

        private void write(Canvas c, float x, float y, String text) {
            paint.setColor(0xDDFFFFFF);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(0.4f * u);
            c.drawText(text, x, y + 0.14f * u, paint);
        }

        @Override
        protected void onDraw(Canvas c) {
            float x = 2.3f * u, y = h - 3.6f * u;
            paint.setColor(0x55FFFFFF);
            c.drawRect(x - 0.65f * u, y - 1.9f * u, x + 0.65f * u, y + 1.9f * u, paint);
            c.drawRect(x - 1.9f * u, y - 0.65f * u, x - 0.65f * u, y + 0.65f * u, paint);
            c.drawRect(x + 0.65f * u, y - 0.65f * u, x + 1.9f * u, y + 0.65f * u, paint);
            circle(c, w - 1.3f * u, h - 4.2f * u, 0.95f * u, "A");
            circle(c, w - 3.2f * u, h - 3.0f * u, 0.95f * u, "B");
            box(c, 1.4f * u, shoulder, 1.2f * u, 0.55f * u, "L");
            box(c, w - 1.4f * u, shoulder, 1.2f * u, 0.55f * u, "R");
            box(c, w / 2 - 1.1f * u, h - 0.8f * u, 0.9f * u, 0.4f * u, "SELECT");
            box(c, w / 2 + 1.1f * u, h - 0.8f * u, 0.9f * u, 0.4f * u, "START");
            box(c, w / 2, 0.7f * u, 1.6f * u, 0.45f * u, label);
        }

        private boolean in(float x, float y, float cx, float cy, float halfW, float halfH) {
            return Math.abs(x - cx) < halfW && Math.abs(y - cy) < halfH;
        }

        private int hit(float x, float y) {
            int mask = 0;
            float dx = x - 2.3f * u, dy = y - (h - 3.6f * u);
            float far = (float) Math.hypot(dx, dy);
            if (far < 2.4f * u && far > 0.3f * u) {
                if (Math.abs(dx) > 0.4f * Math.abs(dy)) mask |= dx > 0 ? 1 << 4 : 1 << 5;
                if (Math.abs(dy) > 0.4f * Math.abs(dx)) mask |= dy > 0 ? 1 << 7 : 1 << 6;
            }
            if (Math.hypot(x - (w - 1.3f * u), y - (h - 4.2f * u)) < 1.2f * u) mask |= 1;
            if (Math.hypot(x - (w - 3.2f * u), y - (h - 3.0f * u)) < 1.2f * u) mask |= 2;
            if (in(x, y, 1.4f * u, shoulder, 1.4f * u, 0.8f * u)) mask |= 1 << 9;
            if (in(x, y, w - 1.4f * u, shoulder, 1.4f * u, 0.8f * u)) mask |= 1 << 8;
            if (in(x, y, w / 2 - 1.1f * u, h - 0.8f * u, u, 0.6f * u)) mask |= 1 << 2;
            if (in(x, y, w / 2 + 1.1f * u, h - 0.8f * u, u, 0.6f * u)) mask |= 1 << 3;
            return mask;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN
                    && in(e.getX(), e.getY(), w / 2, 0.7f * u, 1.6f * u, 0.7f * u)) {
                menu();
                return true;
            }
            int mask = 0;
            boolean end = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
            for (int i = 0; !end && i < e.getPointerCount(); i++) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == e.getActionIndex()) continue;
                mask |= hit(e.getX(i), e.getY(i));
            }
            press(mask);
            return true;
        }
    }

    private void say(String text) {
        runOnUiThread(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show());
    }

    private String addresses() {
        StringBuilder text = new StringBuilder();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        text.append(n.getName()).append(": ").append(a.getHostAddress()).append('\n');
                    }
                }
            }
        } catch (SocketException ignored) { }
        return text.toString();
    }

    private void host() {
        if (!loaded || joined) {
            say("Open a game first");
            return;
        }
        new AlertDialog.Builder(this).setTitle("Host address")
                .setMessage(addresses()).setPositiveButton("OK", null).show();
        if (server != null) return;
        try {
            server = new ServerSocket(PORT);
        } catch (IOException e) {
            say("Could not host");
            return;
        }
        new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    int slot = clients[1] == null ? 1 : clients[2] == null ? 2 : 0;
                    if (slot == 0) {
                        s.close();
                        continue;
                    }
                    clients[slot] = s;
                    s.setTcpNoDelay(true);
                    new Thread(() -> send(s, slot)).start();
                    new Thread(() -> receive(s, slot)).start();
                    say("Player " + (slot + 1) + " joined");
                } catch (IOException ignored) { }
            }
        }).start();
    }

    private void receive(Socket s, int slot) {
        try {
            DataInputStream in = new DataInputStream(s.getInputStream());
            while (true) keys(slot, in.readInt());
        } catch (IOException e) {
            keys(slot, 0);
            try { s.close(); } catch (IOException ignored) { }
            clients[slot] = null;
            say("Player " + (slot + 1) + " left");
        }
    }

    private void send(Socket s, int slot) {
        Bitmap picture = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888);
        ByteBuffer raw = ByteBuffer.allocate(SIZE);
        byte[] packed = new byte[SIZE + 1024];
        short[] sound = new short[2048];
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(s.getOutputStream(), 65536));
            out.writeByte(slot);
            out.flush();
            int last = -1;
            long shown = 0;
            while (!s.isClosed()) {
                int n = audio(slot, sound);
                if (n > 0) {
                    out.writeByte(1);
                    out.writeInt(n);
                    for (int i = 0; i < n; i++) out.writeShort(sound[i]);
                }
                long now = System.currentTimeMillis();
                if (now - shown >= 32) {
                    int frames = draw(picture, slot);
                    if (frames != last) {
                        last = frames;
                        shown = now;
                        raw.clear();
                        picture.copyPixelsToBuffer(raw);
                        deflater.reset();
                        deflater.setInput(raw.array());
                        deflater.finish();
                        int length = 0;
                        while (!deflater.finished()) {
                            length += deflater.deflate(packed, length, packed.length - length);
                        }
                        out.writeByte(0);
                        out.writeInt(length);
                        out.write(packed, 0, length);
                    }
                }
                out.flush();
                Thread.sleep(10);
            }
        } catch (IOException | InterruptedException ignored) {
        } finally {
            deflater.end();
        }
    }

    private void askAddress() {
        EditText input = new EditText(this);
        input.setHint("192.168.x.x");
        new AlertDialog.Builder(this).setTitle("Host address").setView(input)
                .setPositiveButton("Join", (d, w) -> join(input.getText().toString().trim()))
                .show();
    }

    private void join(String address) {
        if (loaded || joined) {
            say("Close and reopen the app, then tap Join");
            return;
        }
        new Thread(() -> {
            try {
                link = new Socket();
                link.connect(new InetSocketAddress(address, PORT), 5000);
                link.setTcpNoDelay(true);
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(link.getInputStream(), 65536));
                toHost = new DataOutputStream(link.getOutputStream());
                int slot = in.readByte();
                joined = true;
                runOnUiThread(() -> {
                    pad.label = "MENU - P" + (slot + 1);
                    pad.invalidate();
                });
                byte[] raw = new byte[SIZE];
                Inflater inflater = new Inflater();
                while (true) {
                    int type = in.readByte();
                    int length = in.readInt();
                    if (length <= 0 || length > SIZE + 1024) throw new IOException();
                    if (type == 1) {
                        short[] data = new short[length];
                        for (int i = 0; i < length; i++) data[i] = in.readShort();
                        while (!incoming.offer(data)) incoming.poll();
                        continue;
                    }
                    byte[] packed = new byte[length];
                    in.readFully(packed);
                    inflater.reset();
                    inflater.setInput(packed);
                    int done = 0;
                    while (done < SIZE && !inflater.finished()) {
                        int got = inflater.inflate(raw, done, SIZE - done);
                        if (got == 0) throw new IOException();
                        done += got;
                    }
                    if (pending) continue;
                    pending = true;
                    ByteBuffer copy = ByteBuffer.wrap(raw.clone());
                    runOnUiThread(() -> {
                        bitmap.copyPixelsFromBuffer(copy);
                        screen.invalidate();
                        pending = false;
                    });
                }
            } catch (IOException | DataFormatException e) {
                joined = false;
                say("Disconnected from host");
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (result != RESULT_OK || data == null || joined) return;
        loaded = false;
        stop();
        File file = new File(getFilesDir(), "game.gba");
        try (InputStream in = getContentResolver().openInputStream(data.getData());
             OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[65536];
            int size;
            while ((size = in.read(buffer)) > 0) out.write(buffer, 0, size);
        } catch (IOException e) {
            say("Could not read file");
            return;
        }
        loaded = start(file.getPath());
        if (!loaded) say("Could not load game");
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
        press(0);
        pause(true);
        Choreographer.getInstance().removeFrameCallback(tick);
    }

    @Override
    protected void onDestroy() {
        alive = false;
        try {
            if (server != null) server.close();
            if (link != null) link.close();
            for (Socket s : clients) if (s != null) s.close();
        } catch (IOException ignored) { }
        stop();
        super.onDestroy();
    }
}

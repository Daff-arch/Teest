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
    private native void setPlayers(int count);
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
        String[] items = {"Open game", "Host", "Join",
                "Adjust buttons", "Screen filter", "Reset buttons", "Players"};
        new AlertDialog.Builder(this).setItems(items, (d, which) -> {
            if (which == 0) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, 1);
            } else if (which == 1) {
                host();
            } else if (which == 2) {
                find();
            } else if (which == 3) {
                pad.editing = true;
                pad.invalidate();
            } else if (which == 4) {
                chooseFilter();
            } else if (which == 5) {
                pad.reset();
            } else if (which == 6) {
                choosePlayers();
            }
        }).show();
    }
   
    private void choosePlayers() {
        if (loaded || joined) {
            say("Close and reopen the app first");
            return;
        }
        new AlertDialog.Builder(this).setItems(new String[]{"2 players", "3 players"}, (d, which) ->
                getPreferences(MODE_PRIVATE).edit().putInt("players", which + 2).apply()).show();
    }
    
    private void chooseFilter() {
        String[] names = {"Sharp", "Smooth", "LCD grid", "Scanlines", "GBA colors"};
        new AlertDialog.Builder(this).setItems(names, (d, which) -> {
            getPreferences(MODE_PRIVATE).edit().putInt("filter", which).apply();
            applyFilter();
            pad.invalidate();
        }).show();
    }

    private void applyFilter() {
        int filter = getPreferences(MODE_PRIVATE).getInt("filter", 0);
        BitmapDrawable picture = (BitmapDrawable) screen.getDrawable();
        picture.setFilterBitmap(filter == 1);
        picture.setColorFilter(filter != 4 ? null : new ColorMatrixColorFilter(new float[]{
                0.82f, 0.18f, 0, 0, 0,
                0.12f, 0.76f, 0.12f, 0, 0,
                0, 0.18f, 0.82f, 0, 0,
                0, 0, 0, 1, 0}));
        screen.invalidate();
    }

    private class Pad extends View {
        String label = "MENU - P1";
        boolean editing;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String[] names = {"", "A", "B", "L", "R", "SELECT", "START"};
        private final float[] halfW = {1.9f, 0.95f, 0.95f, 1.2f, 1.2f, 0.9f, 0.9f};
        private final float[] halfH = {1.9f, 0.95f, 0.95f, 0.55f, 0.55f, 0.4f, 0.4f};
        private final int[] bits = {0, 0, 1, 9, 8, 2, 3};
        private final float[] x = new float[7], y = new float[7], size = new float[7];
        private float u, w, h;
        private int picked = 1;
        private boolean dragging;

        Pad(Context context) {
            super(context);
            applyFilter();
        }

        @Override
        protected void onSizeChanged(int width, int height, int oldW, int oldH) {
            w = width;
            h = height;
            u = Math.min(w, h) / 10;
            load();
            boolean tall = h > w;
            screen.post(() -> {
                screen.setPadding(0, tall ? (int) (1.4f * u) : 0, 0, 0);
                screen.setScaleType(tall ? ImageView.ScaleType.FIT_START
                        : ImageView.ScaleType.FIT_CENTER);
            });
        }

        private String key(String name, int i) {
            return (h > w ? "p" : "l") + name + i;
        }

        private void load() {
            float shoulder = h > w ? h - 6.8f * u : 1.5f * u;
            float[] dx = {2.3f * u, w - 1.3f * u, w - 3.2f * u, 1.4f * u, w - 1.4f * u,
                    w / 2 - 1.1f * u, w / 2 + 1.1f * u};
            float[] dy = {h - 3.6f * u, h - 4.2f * u, h - 3 * u, shoulder, shoulder,
                    h - 0.8f * u, h - 0.8f * u};
            android.content.SharedPreferences p = getPreferences(MODE_PRIVATE);
            for (int i = 0; i < 7; i++) {
                x[i] = p.getFloat(key("x", i), dx[i] / w) * w;
                y[i] = p.getFloat(key("y", i), dy[i] / h) * h;
                size[i] = p.getFloat(key("s", i), 1);
            }
        }

        private void save() {
            getPreferences(MODE_PRIVATE).edit()
                    .putFloat(key("x", picked), x[picked] / w)
                    .putFloat(key("y", picked), y[picked] / h)
                    .putFloat(key("s", picked), size[picked]).apply();
        }

        void reset() {
            android.content.SharedPreferences.Editor e = getPreferences(MODE_PRIVATE).edit();
            for (int i = 0; i < 7; i++) {
                e.remove(key("x", i)).remove(key("y", i)).remove(key("s", i));
            }
            e.apply();
            load();
            invalidate();
        }

        private void write(Canvas c, float cx, float cy, String text) {
            paint.setColor(0xDDFFFFFF);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(0.4f * u);
            c.drawText(text, cx, cy + 0.14f * u, paint);
        }

        private void box(Canvas c, float cx, float cy, float bw, float bh, String text) {
            paint.setColor(0x55FFFFFF);
            c.drawRoundRect(cx - bw, cy - bh, cx + bw, cy + bh, bh, bh, paint);
            write(c, cx, cy, text);
        }

        private void overlay(Canvas c) {
            int filter = getPreferences(MODE_PRIVATE).getInt("filter", 0);
            if (filter != 2 && filter != 3) return;
            boolean tall = h > w;
            int gap = tall ? (int) (1.4f * u) : 0;
            float s = Math.min(w / 240, (h - gap) / 160);
            float left = tall ? 0 : (w - 240 * s) / 2;
            float top = tall ? gap : (h - 160 * s) / 2;
            paint.setColor(0x66000000);
            paint.setStrokeWidth(s * (filter == 2 ? 0.2f : 0.4f));
            for (int i = 0; i < 160; i++) {
                c.drawLine(left, top + i * s, left + 240 * s, top + i * s, paint);
            }
            for (int i = 0; filter == 2 && i < 240; i++) {
                c.drawLine(left + i * s, top, left + i * s, top + 160 * s, paint);
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            overlay(c);
            for (int i = 0; i < 7; i++) {
                float bw = halfW[i] * size[i] * u, bh = halfH[i] * size[i] * u;
                if (i == 0) {
                    paint.setColor(0x55FFFFFF);
                    float t = bw / 3;
                    c.drawRect(x[0] - t, y[0] - bh, x[0] + t, y[0] + bh, paint);
                    c.drawRect(x[0] - bw, y[0] - t, x[0] - t, y[0] + t, paint);
                    c.drawRect(x[0] + t, y[0] - t, x[0] + bw, y[0] + t, paint);
                } else {
                    box(c, x[i], y[i], bw, bh, names[i]);
                }
                if (editing && i == picked) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(0.1f * u);
                    paint.setColor(Color.YELLOW);
                    c.drawRect(x[i] - bw, y[i] - bh, x[i] + bw, y[i] + bh, paint);
                    paint.setStyle(Paint.Style.FILL);
                }
            }
            box(c, w / 2, 0.7f * u, 1.6f * u, 0.45f * u, editing ? "DONE" : label);
            if (editing) {
                box(c, w / 2 - u, 1.9f * u, 0.8f * u, 0.5f * u, "-");
                box(c, w / 2 + u, 1.9f * u, 0.8f * u, 0.5f * u, "+");
            }
        }

        private boolean in(float px, float py, float cx, float cy, float bw, float bh) {
            return Math.abs(px - cx) < bw && Math.abs(py - cy) < bh;
        }

        private boolean on(int i, float px, float py) {
            return in(px, py, x[i], y[i], (halfW[i] * size[i] + 0.2f) * u,
                    (halfH[i] * size[i] + 0.2f) * u);
        }

        private int hit(float px, float py) {
            int mask = 0;
            float dx = px - x[0], dy = py - y[0];
            float far = (float) Math.hypot(dx, dy);
            if (far < 2.4f * size[0] * u && far > 0.3f * size[0] * u) {
                if (Math.abs(dx) > 0.4f * Math.abs(dy)) mask |= dx > 0 ? 1 << 4 : 1 << 5;
                if (Math.abs(dy) > 0.4f * Math.abs(dx)) mask |= dy > 0 ? 1 << 7 : 1 << 6;
            }
            for (int i = 1; i < 7; i++) {
                if (on(i, px, py)) mask |= 1 << bits[i];
            }
            return mask;
        }

        private void edit(MotionEvent e) {
            float px = e.getX(), py = e.getY();
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                dragging = false;
                if (in(px, py, w / 2, 0.7f * u, 1.6f * u, 0.6f * u)) {
                    editing = false;
                } else if (in(px, py, w / 2 - u, 1.9f * u, u, 0.6f * u)) {
                    size[picked] = Math.max(0.5f, size[picked] - 0.1f);
                    save();
                } else if (in(px, py, w / 2 + u, 1.9f * u, u, 0.6f * u)) {
                    size[picked] = Math.min(2, size[picked] + 0.1f);
                    save();
                } else {
                    for (int i = 0; i < 7; i++) {
                        if (on(i, px, py)) {
                            picked = i;
                            dragging = true;
                        }
                    }
                }
            } else if (action == MotionEvent.ACTION_MOVE && dragging) {
                x[picked] = Math.max(0, Math.min(w, px));
                y[picked] = Math.max(0, Math.min(h, py));
            } else if (action == MotionEvent.ACTION_UP && dragging) {
                save();
            }
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (editing) {
                edit(e);
                return true;
            }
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
        new Thread(this::answer).start();
        new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    boolean three = getPreferences(MODE_PRIVATE).getInt("players", 3) == 3;
                    int slot = clients[1] == null ? 1 : three && clients[2] == null ? 2 : 0;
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

    private static final int FIND_PORT = 5556;
    private DatagramSocket beacon;

    private void askAddress() {
        EditText input = new EditText(this);
        input.setHint("192.168.x.x");
        input.setText(getPreferences(MODE_PRIVATE).getString("host", ""));
        new AlertDialog.Builder(this).setTitle("Host address").setView(input)
                .setPositiveButton("Join", (d, w) -> join(input.getText().toString().trim()))
                .show();
    }

    private void find() {
        if (loaded || joined) {
            say("Close and reopen the app, then tap Join");
            return;
        }
        say("Looking for host...");
        new Thread(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                s.setSoTimeout(2000);
                List<InetAddress> targets = new ArrayList<>();
                targets.add(InetAddress.getByName("255.255.255.255"));
                for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    for (InterfaceAddress a : n.getInterfaceAddresses()) {
                        if (a.getBroadcast() != null) targets.add(a.getBroadcast());
                    }
                }
                byte[] ask = "FIND_TRIPLELINK".getBytes();
                for (InetAddress target : targets) {
                    try {
                        s.send(new DatagramPacket(ask, ask.length, target, FIND_PORT));
                    } catch (IOException ignored) { }
                }
                DatagramPacket reply = new DatagramPacket(new byte[64], 64);
                s.receive(reply);
                String address = reply.getAddress().getHostAddress();
                runOnUiThread(() -> join(address));
            } catch (IOException e) {
                runOnUiThread(this::askAddress);
            }
        }).start();
    }

    private void answer() {
        try {
            beacon = new DatagramSocket(FIND_PORT);
            byte[] here = "TRIPLELINK".getBytes();
            while (true) {
                DatagramPacket ask = new DatagramPacket(new byte[64], 64);
                beacon.receive(ask);
                if (new String(ask.getData(), 0, ask.getLength()).equals("FIND_TRIPLELINK")) {
                    beacon.send(new DatagramPacket(here, here.length, ask.getSocketAddress()));
                }
            }
        } catch (IOException ignored) { }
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
                getPreferences(MODE_PRIVATE).edit().putString("host", address).apply();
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
        setPlayers(getPreferences(MODE_PRIVATE).getInt("players", 3));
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
        if (beacon != null) beacon.close();
        try {
            if (server != null) server.close();
            if (link != null) link.close();
            for (Socket s : clients) if (s != null) s.close();
        } catch (IOException ignored) { }
        stop();
        super.onDestroy();
    }
}

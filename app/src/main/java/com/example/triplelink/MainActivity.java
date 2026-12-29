package com.example.triplelink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.os.Bundle;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.WindowManager;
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

    private static final int PORT = 5555, SIZE = 240 * 160 * 4;

    private Bitmap bitmap;
    private ImageView screen;
    private Button view;
    private int player, held;
    private boolean visible, loaded;
    private volatile boolean joined, pending;

    private ServerSocket server;
    private final Socket[] clients = new Socket[3];
    private Socket link;
    private DataOutputStream toHost;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();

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
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        bitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(this);
        add(top, "Open", () -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, 1);
        });
        add(top, "Host", this::host);
        add(top, "Join", this::askAddress);
        root.addView(top);

        view = new Button(this);
        view.setText("Player 1 - tap to switch");
        view.setOnClickListener(v -> {
            if (joined) return;
            press(0);
            player = (player + 1) % 3;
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

    private void add(LinearLayout line, String name, Runnable action) {
        Button b = new Button(this);
        b.setText(name);
        b.setOnClickListener(v -> action.run());
        line.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void press(int value) {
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

    private void row(LinearLayout root, String[] names, int[] bits) {
        LinearLayout line = new LinearLayout(this);
        for (int n = 0; n < names.length; n++) {
            final int mask = 1 << bits[n];
            Button b = new Button(this);
            b.setText(names[n]);
            b.setOnTouchListener((v, e) -> {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) press(held | mask);
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) press(held & ~mask);
                return true;
            });
            line.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(line);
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
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            out.writeByte(slot);
            int last = -1;
            while (!s.isClosed()) {
                long begin = System.currentTimeMillis();
                int frames = draw(picture, slot);
                if (frames != last) {
                    last = frames;
                    raw.clear();
                    picture.copyPixelsToBuffer(raw);
                    deflater.reset();
                    deflater.setInput(raw.array());
                    deflater.finish();
                    int length = 0;
                    while (!deflater.finished()) {
                        length += deflater.deflate(packed, length, packed.length - length);
                    }
                    out.writeInt(length);
                    out.write(packed, 0, length);
                    out.flush();
                }
                Thread.sleep(Math.max(1, 33 - (System.currentTimeMillis() - begin)));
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
                DataInputStream in = new DataInputStream(link.getInputStream());
                toHost = new DataOutputStream(link.getOutputStream());
                int slot = in.readByte();
                joined = true;
                runOnUiThread(() -> view.setText("You are Player " + (slot + 1)));
                byte[] raw = new byte[SIZE];
                Inflater inflater = new Inflater();
                while (true) {
                    int length = in.readInt();
                    if (length <= 0 || length > SIZE + 1024) throw new IOException();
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
        stop();
        loaded = false;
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
        try {
            if (server != null) server.close();
            if (link != null) link.close();
            for (Socket s : clients) if (s != null) s.close();
        } catch (IOException ignored) { }
        stop();
        super.onDestroy();
    }
}

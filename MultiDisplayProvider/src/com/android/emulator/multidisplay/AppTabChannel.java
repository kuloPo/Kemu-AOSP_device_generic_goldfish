package com.android.emulator.multidisplay;

import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AppTabChannel {
    interface Listener {
        void connected(String generation);
        void command(JSONObject command);
        void disconnected();
    }

    private final Handler main;
    private final Listener listener;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private volatile ParcelFileDescriptor current;
    private volatile boolean stopped;

    AppTabChannel(Handler main, Listener listener) {
        this.main = main;
        this.listener = listener;
        new Thread(this::listen, "KemuTabChannel").start();
    }

    void send(JSONObject message) {
        send(message.toString().getBytes(StandardCharsets.UTF_8));
    }

    // An icon packet precedes the snapshot introducing its token. An empty PNG retires it.
    void sendIcon(String token, byte[] png) {
        byte[] key = token.getBytes(StandardCharsets.US_ASCII);
        send(ByteBuffer.allocate(2 + key.length + png.length)
                .put((byte) 'I').put(key).put((byte) 0).put(png).array());
    }

    private void send(byte[] bytes) {
        ParcelFileDescriptor fd = current;
        if (fd == null || stopped) return;
        writer.execute(() -> {
            if (fd != current) return;
            try {
                DataOutputStream out = new DataOutputStream(new FileOutputStream(fd.getFileDescriptor()));
                out.writeInt(Integer.reverseBytes(bytes.length));
                out.write(bytes);
            } catch (IOException e) {
                close(fd);
            }
        });
    }

    private void listen() {
        while (!stopped) {
            int raw = MultiDisplayService.nativeOpenTabs();
            if (raw >= 0) {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.adoptFd(raw)) {
                    current = fd;
                    if (stopped) return;
                    main.post(() -> listener.connected(UUID.randomUUID().toString()));
                    DataInputStream in = new DataInputStream(new FileInputStream(fd.getFileDescriptor()));
                    while (!stopped) {
                        int length = Integer.reverseBytes(in.readInt());
                        if (length <= 0 || length > 4096) throw new IOException("Invalid command size");
                        byte[] data = new byte[length];
                        in.readFully(data);
                        JSONObject command = new JSONObject(new String(data, StandardCharsets.UTF_8));
                        main.post(() -> listener.command(command));
                    }
                } catch (Exception e) {
                    if (!stopped) Log.w("KemuTabs", "Control channel disconnected", e);
                } finally {
                    current = null;
                    main.post(listener::disconnected);
                }
            }
            if (!stopped) SystemClock.sleep(1000);
        }
    }

    private static void close(ParcelFileDescriptor fd) {
        try { fd.close(); } catch (IOException ignored) { }
    }

    void stop() {
        stopped = true;
        ParcelFileDescriptor fd = current;
        if (fd != null) close(fd);
        writer.shutdownNow();
    }
}

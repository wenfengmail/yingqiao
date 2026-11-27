package dev.mobiledesktop.phone;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.system.Os;
import android.view.Surface;

import dev.mobiledesktop.link.AvcDecoder;
import dev.mobiledesktop.link.Wire;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class GateStream implements AutoCloseable {
    static final int WIDTH = Wire.WIDTH, HEIGHT = Wire.HEIGHT, DPI = 240;
    final String generation = UUID.randomUUID().toString().replace("-", "");
    final AvcDecoder preview = new AvcDecoder();
    int displayId;
    private volatile String failure;
    private volatile String serverError;
    private volatile boolean closing;
    private final CompletableFuture<Integer> created = new CompletableFuture<>();
    private Path path;
    private Process child;
    private int childPid;
    private LocalSocket video, audio, control;
    private Thread decoder, audioPump;

    void start(Context context, Surface output, boolean decorations, TvSender tv) throws Exception {
        byte[] server;
        try (var in = context.getAssets().open("scrcpy-g0.jar")) { server = in.readAllBytes(); }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(server));
        if (!hash.equals(BuildConfig.SERVER_SHA256)) throw new IOException("SERVER_CHECKSUM_MISMATCH");
        path = Files.createTempDirectory(Path.of("/data/local/tmp"), "mdg0-");
        Os.chmod(path.toString(), 0700);
        Path jar = Files.write(path.resolve("server.jar"), server);
        Os.chmod(jar.toString(), 0400);
        int scid = new SecureRandom().nextInt() & Integer.MAX_VALUE;
        String hex = String.format(Locale.ROOT, "%08x", scid);
        boolean sound = tv != null && tv.hasAudio();
        var builder = new ProcessBuilder("/system/bin/app_process", "/", "com.genymobile.scrcpy.Server", "3.3.4",
                "scid=" + hex, "tunnel_forward=true", "video=true", "audio=" + sound, "control=true",
                "audio_source=output", "audio_dup=false", "audio_codec=raw",
                "new_display=" + WIDTH + "x" + HEIGHT + "/" + DPI, "video_codec=h264",
                "video_bit_rate=5000000", "max_fps=30", "video_codec_options=i-frame-interval=1",
                "vd_destroy_content=" + (output != null),
                "vd_system_decorations=" + decorations, "clipboard_autosync=false", "cleanup=true",
                "send_device_meta=false", "send_dummy_byte=true", "send_codec_meta=true",
                "send_frame_meta=true", "downsize_on_error=false").redirectErrorStream(true);
        builder.environment().put("CLASSPATH", jar.toString());
        builder.environment().put("MDG0_SESSION", generation);
        child = builder.start();
        // Android 14–16's libcore UNIXProcess does not expose Process.pid() publicly.
        var pidField = child.getClass().getDeclaredField("pid");
        pidField.setAccessible(true);
        childPid = pidField.getInt(child);
        new Thread(this::readEvents, "g0-server-events").start();
        video = connect(hex);
        video.setSoTimeout(5000);
        DataInputStream input = new DataInputStream(new BufferedInputStream(video.getInputStream(), 65536));
        if (input.readUnsignedByte() != 0) throw new IOException("INVALID_DUMMY_BYTE");
        if (sound) audio = connect(hex);
        control = connect(hex);
        if (audio != null) {
            audioPump = new Thread(() -> {
                try (var in = new DataInputStream(new BufferedInputStream(audio.getInputStream()))) {
                    tv.forwardAudio(in);
                } catch (IOException e) {
                    if (!closing) android.util.Log.w("MobileDesktop", "TV_AUDIO_STOPPED " + e.getClass().getSimpleName());
                }
            }, "md-phone-audio");
            audioPump.start();
        }
        // An empty virtual display may not produce a frame until the user launches a probe.
        video.setSoTimeout(0);
        decoder = new Thread(() -> {
            try {
                preview.decode(input, output, tv == null ? null : tv::offer, () -> {
                    try { video.shutdownInput(); } catch (IOException ignored) {}
                }, false);
            } catch (Exception e) {
                if (!closing) {
                    fail("VIDEO_PREVIEW_FAILED: " + e.getMessage());
                    android.util.Log.w("MobileDesktop", "CAST_PREVIEW_FAILED " + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
                    if (tv != null) tv.close();
                }
            }
        }, "g0-decoder");
        decoder.start();
        try {
            displayId = created.get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("DISPLAY_EVENT_TIMEOUT", e);
        }
        verifyDisplay();
    }

    private LocalSocket connect(String scid) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        IOException last;
        do {
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(new LocalSocketAddress("scrcpy_" + scid));
                var peer = socket.getPeerCredentials();
                if (peer.getUid() != android.os.Process.myUid() || peer.getPid() != childPid) {
                    socket.close();
                    throw new SecurityException("INVALID_LOCAL_SOCKET_PEER");
                }
                return socket;
            } catch (IOException e) {
                socket.close();
                last = e;
            }
            if (!child.isAlive()) break;
            Thread.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("LOCAL_SOCKET_UNAVAILABLE " + (serverError == null ? "" : serverError), last);
    }

    private void readEvents() {
        try (var reader = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.startsWith("[server] ERROR:")) serverError = line.substring(0, Math.min(line.length(), 240));
                if (!line.startsWith("MDG0/1 " + generation + " ")) continue;
                var fields = line.split(" ");
                int id = Integer.parseInt(fields[3]);
                if (id <= 0) throw new IOException("INVALID_DISPLAY_ID");
                if ("DESTROYED".equals(fields[2])) {
                    failure = "DISPLAY_LOST";
                    break;
                }
                if (fields.length != 8 || Integer.parseInt(fields[4]) != WIDTH || Integer.parseInt(fields[5]) != HEIGHT
                        || Integer.parseInt(fields[6]) != DPI || Integer.parseInt(fields[7]) != 0) {
                    throw new IOException("UNSUPPORTED_DISPLAY_GEOMETRY");
                }
                if ("CREATED".equals(fields[2])) {
                    if (!created.complete(id)) throw new IOException("DUPLICATE_DISPLAY_EVENT");
                } else if (!"CHANGED".equals(fields[2]) || !created.isDone() || created.getNow(-1) != id) {
                    throw new IOException("INVALID_DISPLAY_EVENT");
                }
            }
            if (!closing) fail("SERVER_EXITED" + (serverError == null ? "" : ": " + serverError));
        } catch (Exception e) {
            if (!closing) fail("DISPLAY_EVENT_ERROR: " + e.getMessage());
        }
    }

    private void fail(String reason) {
        if (failure == null) failure = reason;
        created.completeExceptionally(new IOException(reason));
    }

    private Object getDisplayInfo() throws Exception {
        var global = Class.forName("android.hardware.display.DisplayManagerGlobal");
        return global.getMethod("getDisplayInfo", int.class).invoke(global.getMethod("getInstance").invoke(null), displayId);
    }

    private boolean matchesDisplay(Object info) throws Exception {
        return info != null && ("MDG0-" + generation).equals(info.getClass().getField("name").get(info))
                && info.getClass().getField("ownerUid").getInt(info) == android.os.Process.myUid()
                && info.getClass().getField("type").getInt(info) == 5;
    }

    boolean ownsDisplay() throws Exception {
        return displayId > 0 && matchesDisplay(getDisplayInfo());
    }

    void verifyDisplay() throws Exception {
        if (failure != null) throw new IOException(failure);
        Object info = getDisplayInfo();
        if (displayId <= 0 || !matchesDisplay(info)) throw new IOException("DISPLAY_OWNERSHIP_NOT_CONFIRMED");
        var type = info.getClass();
        if (type.getField("logicalWidth").getInt(info) != WIDTH || type.getField("logicalHeight").getInt(info) != HEIGHT
                || type.getField("logicalDensityDpi").getInt(info) != DPI || type.getField("rotation").getInt(info) != 0) {
            throw new IOException("UNSUPPORTED_DISPLAY_GEOMETRY");
        }
    }

    long awaitSettledPreview() throws Exception {
        long start = SystemClock.elapsedRealtime();
        while (SystemClock.elapsedRealtime() - start < 7000) {
            if (failure != null) throw new IOException(failure);
            long settled = preview.settledPts(start, SystemClock.elapsedRealtime());
            if (settled != Wire.NO_FRAME) return settled;
            Thread.sleep(20);
        }
        throw new IOException("PREVIEW_TRANSITION_TIMEOUT");
    }

    void tap(int x, int y) throws Exception {
        if (!preview.hasOutput() || x < 0 || y < 0 || x >= WIDTH || y >= HEIGHT) throw new IOException("PREVIEW_INPUT_NOT_READY");
        var bytes = new java.io.ByteArrayOutputStream(64);
        var out = new DataOutputStream(bytes);
        touchPacket(out, 0, x, y);
        touchPacket(out, 1, x, y);
        control.getOutputStream().write(bytes.toByteArray());
    }

    void touch(int action, int x, int y) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream(32);
        touchPacket(new DataOutputStream(bytes), action, x, y);
        control.getOutputStream().write(bytes.toByteArray());
    }

    void contextClick(int x, int y) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream(64);
        var out = new DataOutputStream(bytes);
        touchPacket(out, 0, -1, x, y, 2, 2);
        touchPacket(out, 1, -1, x, y, 2, 0);
        control.getOutputStream().write(bytes.toByteArray());
    }

    void zoom(int action, int x, int y, int radius) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream(64);
        var out = new DataOutputStream(bytes);
        if (action == 1) touchPacket(out, action, 2, x + radius, y, 0, 0);
        touchPacket(out, action, 1, x - radius, y, 0, 0);
        if (action != 1) touchPacket(out, action, 2, x + radius, y, 0, 0);
        control.getOutputStream().write(bytes.toByteArray());
    }

    private static void touchPacket(DataOutputStream out, int action, int x, int y) throws IOException {
        touchPacket(out, action, 0, x, y, 0, 0);
    }

    private static void touchPacket(DataOutputStream out, int action, long pointer, int x, int y,
                                    int button, int buttons) throws IOException {
        out.writeByte(2); // Inject touch; scrcpy 3.3.4 control protocol.
        out.writeByte(action);
        out.writeLong(pointer);
        position(out, x, y);
        out.writeShort(action == 1 ? 0 : 0xffff);
        out.writeInt(button);
        out.writeInt(buttons);
    }

    private static void position(DataOutputStream out, int x, int y) throws IOException {
        out.writeInt(x);
        out.writeInt(y);
        out.writeShort(WIDTH);
        out.writeShort(HEIGHT);
    }

    @Override public void close() throws Exception {
        closing = true;
        preview.stop();
        try {
            if (audio != null) {
                try { audio.shutdownInput(); } catch (IOException ignored) {}
                audio.close();
            }
            if (control != null) control.close();
        } finally {
            try {
                if (video != null) {
                    try {
                        video.shutdownInput();
                    } catch (IOException ignored) {
                        // The peer may already have disconnected.
                    } finally {
                        video.close();
                    }
                }
            } finally {
                try {
                    if (child != null && !child.waitFor(2, TimeUnit.SECONDS)) {
                        child.destroyForcibly();
                        if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IOException("SERVER_STILL_RUNNING");
                    }
                    if (decoder != null) {
                        decoder.join(2000);
                        if (decoder.isAlive()) throw new IOException("DECODER_STILL_RUNNING");
                    }
                    if (audioPump != null) {
                        audioPump.join(2000);
                        if (audioPump.isAlive()) throw new IOException("AUDIO_PUMP_STILL_RUNNING");
                    }
                    if (displayId > 0) {
                        long timeout = SystemClock.elapsedRealtime() + 3000;
                        while (matchesDisplay(getDisplayInfo()) && SystemClock.elapsedRealtime() < timeout) Thread.sleep(50);
                        if (matchesDisplay(getDisplayInfo())) throw new IOException("DISPLAY_STILL_PRESENT");
                    }
                } finally {
                    if (path != null) {
                        Files.deleteIfExists(path.resolve("server.jar"));
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }
}

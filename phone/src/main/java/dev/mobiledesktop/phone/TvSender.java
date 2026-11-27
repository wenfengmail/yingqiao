package dev.mobiledesktop.phone;

import android.os.SystemClock;
import android.util.Log;

import dev.mobiledesktop.link.AvcDecoder;
import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Authenticated TV peer for exactly one verified GateService session. */
final class TvSender implements AutoCloseable {
    @FunctionalInterface interface Taps { boolean send(TvSender sender, int x, int y); }
    @FunctionalInterface interface Media { boolean dispatch(TvSender sender, int action); }
    @FunctionalInterface interface Desktop { String dispatch(TvSender sender, int action, int argument); }
    private record Packet(long pts, byte[] bytes) {}
    private final ArrayBlockingQueue<Packet> queue = new ArrayBlockingQueue<>(12);
    private final Wire.Channel control, video, audio;
    private volatile String ended;
    private volatile long fence = Wire.NO_FRAME;
    private volatile long recoveryFence = Wire.NO_FRAME;
    private volatile long rendered = Wire.NO_FRAME;
    private volatile long writingSince;
    private volatile Scene scene = Scene.EMPTY;
    private volatile boolean finishing;
    private record InputTiming(long pts, long at) {}
    private final java.util.concurrent.atomic.AtomicReference<InputTiming> timing = new java.util.concurrent.atomic.AtomicReference<>();
    private Packet codecConfig;

    TvSender(Wire.Pair pair, boolean sound) throws Exception {
        control = pair.connect(sound ? Wire.CONTROL_WITH_AUDIO : Wire.CONTROL);
        Wire.Channel picture = null;
        try {
            picture = pair.connect(Wire.VIDEO);
            audio = sound ? pair.connect(Wire.AUDIO) : null;
            video = picture;
        } catch (Exception e) {
            if (picture != null) picture.close();
            control.close();
            throw e;
        }
    }

    void start(Taps taps, List<Wire.App> apps, Media media, Desktop command) {
        new Thread(this::writeVideo, "md-tv-video").start();
        new Thread(() -> readControl(taps, apps, media, command), "md-tv-control").start();
    }

    synchronized void offer(long pts, byte[] data, int length) {
        if (!active()) return;
        boolean config = (pts & AvcDecoder.CONFIG) != 0;
        if (config) codecConfig = new Packet(pts, Arrays.copyOf(data, length));
        if (recoveryFence != Long.MAX_VALUE) {
            if (queue.remainingCapacity() > 0) {
                queue.add(config ? codecConfig : new Packet(pts, Arrays.copyOf(data, length)));
                return;
            }
            queue.clear();
            recoveryFence = Long.MAX_VALUE;
            Log.i("MobileDesktop", "TV_VIDEO_BACKLOG_WAIT_KEYFRAME");
        }
        // Deltas following dropped reference frames are unusable. Resume at the next sync frame.
        if (!config && (pts & AvcDecoder.KEY_FRAME) != 0 && codecConfig != null) {
            queue.add(codecConfig);
            queue.add(new Packet(pts, Arrays.copyOf(data, length)));
            recoveryFence = pts & ~AvcDecoder.KEY_FRAME;
            Log.i("MobileDesktop", "TV_VIDEO_BACKLOG_RESYNC");
        }
    }

    void enable(long pts) { fence = pts; }
    boolean pictureReady() { return fence != Wire.NO_FRAME && rendered >= Math.max(fence, recoveryFence); }
    void scene(Scene next) { scene = next; }
    void finish() { finishing = true; }
    String status() { return ended == null ? "TV 已连接" : ended; }
    boolean active() { return ended == null; }
    boolean hasAudio() { return audio != null; }

    void sampleInput(long pts) {
        if (Log.isLoggable("YingqiaoLatency", Log.DEBUG)) {
            timing.set(new InputTiming(pts, SystemClock.elapsedRealtime()));
        }
    }

    void checkVideoWrite() {
        long since = writingSince;
        if (since != 0 && SystemClock.elapsedRealtime() - since >= 8000 && writingSince == since) {
            end("VIDEO_WRITE_STALLED");
        }
    }

    void forwardAudio(DataInputStream input) throws IOException {
        try {
            int format = input.readInt();
            audio.out.writeInt(format == Wire.PCM ? Wire.PCM : 0);
            audio.out.flush();
            if (format != Wire.PCM) return;
            byte[] data = new byte[Wire.MAX_PCM];
            while (active()) {
                long pts = input.readLong();
                int length = input.readInt();
                if (length <= 0 || length > data.length || length % 4 != 0) throw new IOException("INVALID_PCM_PACKET");
                input.readFully(data, 0, length);
                audio.out.writeLong(pts);
                audio.out.writeInt(length);
                audio.out.write(data, 0, length);
                audio.out.flush();
            }
        } finally {
            audio.close();
        }
    }

    private void writeVideo() {
        try {
            video.out.writeInt(AvcDecoder.AVC);
            video.out.writeInt(Wire.WIDTH);
            video.out.writeInt(Wire.HEIGHT);
            video.out.flush();
            while (active()) {
                Packet packet = queue.poll(250, TimeUnit.MILLISECONDS);
                if (packet == null) continue;
                writingSince = SystemClock.elapsedRealtime();
                video.out.writeLong(packet.pts());
                video.out.writeInt(packet.bytes().length);
                video.out.write(packet.bytes());
                video.out.flush();
                writingSince = 0;
            }
        } catch (Exception e) {
            end("VIDEO_WRITE_" + e.getClass().getSimpleName());
        } finally {
            video.close();
        }
    }

    private void readControl(Taps taps, List<Wire.App> apps, Media media, Desktop command) {
        try {
            while (active()) {
                int op = control.in.readUnsignedByte();
                rendered = control.in.readLong();
                var sample = timing.get();
                if (sample != null && rendered > sample.pts() && timing.compareAndSet(sample, null)) {
                    long elapsed = SystemClock.elapsedRealtime() - sample.at();
                    Log.d("YingqiaoLatency", "tap_to_tv_frame_ack_ms=" + elapsed);
                }
                boolean ready = pictureReady();
                if (op == Wire.APPS) {
                    control.out.writeInt(apps == null ? -1 : apps.size());
                    if (apps != null) for (var app : apps) {
                        control.out.writeUTF(app.label());
                        control.out.writeShort(app.icon().length);
                        control.out.write(app.icon());
                    }
                    control.out.flush();
                    continue;
                }
                if (op == Wire.DESKTOP) {
                    int action = control.in.readUnsignedByte(), argument = control.in.readInt();
                    String error = apps == null ? "当前是验证会话" : command.dispatch(this, action, argument);
                    control.out.writeByte(Wire.DESKTOP_RESULT);
                    control.out.writeUTF(error == null ? "" : error);
                    control.out.flush();
                    continue;
                }
                int answer;
                if (op == Wire.STATE) {
                    answer = finishing ? Wire.ENDED : ready ? Wire.READY : Wire.WAITING;
                } else if (op == Wire.TAP) {
                    int x = control.in.readInt(), y = control.in.readInt();
                    answer = apps == null && ready && x >= 0 && y >= 0 && x < Wire.WIDTH && y < Wire.HEIGHT
                            && taps.send(this, x, y) ? Wire.SENT : Wire.REJECTED;
                } else if (op == Wire.MEDIA) {
                    int action = control.in.readUnsignedByte();
                    answer = ready && apps != null && media.dispatch(this, action) ? Wire.SENT : Wire.REJECTED;
                } else throw new IOException("INVALID_CONTROL_OPERATION");
                control.out.writeByte(answer);
                if (op == Wire.STATE && apps != null && answer != Wire.ENDED) {
                    Wire.writeScene(scene, control.out);
                }
                control.out.flush();
                if (answer == Wire.ENDED) {
                    // Let the TV consume the normal-end notice before video EOF can wake its
                    // connection-error path. The TV closes control as soon as it reads the notice.
                    control.timeout(1500);
                    try { control.in.read(); } catch (IOException ignored) { }
                    end("TV 会话已结束");
                    return;
                }
            }
        } catch (Exception e) {
            end("CONTROL_READ_" + e.getClass().getSimpleName());
        } finally {
            control.close();
        }
    }

    private synchronized void end(String why) {
        if (!active()) return;
        ended = why;
        Log.i("MobileDesktop", "TV_LINK_CLOSED " + why);
        video.abort();
        control.abort();
        if (audio != null) audio.abort();
        queue.clear();
    }

    @Override public void close() { end("TV 会话已停止"); }
}

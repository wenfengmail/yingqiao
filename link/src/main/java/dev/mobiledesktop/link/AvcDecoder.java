package dev.mobiledesktop.link;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import java.io.DataInputStream;
import java.io.IOException;

/** AVC packet ingestion and independent output draining, shared by both previews. */
public final class AvcDecoder {
    public static final int AVC = 0x68323634, MAX_PACKET = 4 * 1024 * 1024;
    public static final long CONFIG = 1L << 63, KEY_FRAME = 1L << 62;
    private volatile long inputPts = Wire.NO_FRAME, outputPts = Wire.NO_FRAME;
    private volatile long renderedPts = Wire.NO_FRAME, lastMovingFrameMs;
    private volatile RuntimeException renderFailure;
    private volatile boolean stopped;

    @FunctionalInterface public interface PacketSink { void offer(long pts, byte[] data, int length); }

    public void decode(DataInputStream input, Surface surface, PacketSink sink, Runnable unblockRead,
                       boolean reportRendered) throws Exception {
        if (input.readInt() != AVC || input.readInt() != Wire.WIDTH || input.readInt() != Wire.HEIGHT) {
            throw new IOException("INVALID_VIDEO_HEADER");
        }
        if (surface == null) {
            if (sink == null) throw new IOException("NO_VIDEO_CONSUMER");
            byte[] data = new byte[MAX_PACKET];
            while (!stopped) {
                long pts = input.readLong();
                int length = readPacket(input, data);
                sink.offer(pts, data, length);
                if ((pts & CONFIG) == 0) outputPts = pts & ~KEY_FRAME;
            }
            return;
        }
        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        Thread renderer = null;
        try {
            var format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, Wire.WIDTH, Wire.HEIGHT);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PACKET);
            if (android.os.Build.VERSION.SDK_INT >= 30 && codec.getCodecInfo()
                    .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            codec.configure(format, surface, null, 0);
            if (reportRendered) {
                codec.setOnFrameRenderedListener((c, pts, nano) -> renderedPts = Math.max(renderedPts, pts),
                        new Handler(Looper.getMainLooper()));
            }
            codec.start();
            renderer = new Thread(() -> render(codec, unblockRead), "md-avc-output");
            renderer.start();
            byte[] data = new byte[MAX_PACKET];
            while (!stopped) {
                long pts = input.readLong();
                int length = readPacket(input, data);
                if (sink != null) sink.offer(pts, data, length);
                long deadline = SystemClock.elapsedRealtime() + 2000;
                int slot;
                while ((slot = codec.dequeueInputBuffer(10_000)) < 0) {
                    if (stopped) return;
                    if (SystemClock.elapsedRealtime() > deadline) throw new IOException("DECODER_STALLED");
                }
                var buffer = codec.getInputBuffer(slot);
                if (buffer == null || buffer.capacity() < length) throw new IOException("VIDEO_PACKET_TOO_LARGE");
                buffer.clear();
                buffer.put(data, 0, length);
                boolean config = (pts & CONFIG) != 0;
                long timestamp = pts & ~(CONFIG | KEY_FRAME);
                if (!config) {
                    if (inputPts == Wire.NO_FRAME || timestamp - inputPts < 80_000) {
                        lastMovingFrameMs = SystemClock.elapsedRealtime();
                    }
                    inputPts = timestamp;
                }
                codec.queueInputBuffer(slot, 0, length, timestamp, config ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0);
            }
        } catch (Exception e) {
            if (renderFailure != null) throw renderFailure;
            throw e;
        } finally {
            stopped = true;
            if (renderer != null) renderer.join(500);
            codec.release();
        }
    }

    private static int readPacket(DataInputStream input, byte[] data) throws IOException {
        int length = input.readInt();
        if (length <= 0 || length > data.length) throw new IOException("INVALID_VIDEO_PACKET_LENGTH");
        input.readFully(data, 0, length);
        return length;
    }

    private void render(MediaCodec codec, Runnable unblockRead) {
        var info = new MediaCodec.BufferInfo();
        try {
            // The final frame may become ready while the video reader is blocked.
            while (!stopped) {
                int slot = codec.dequeueOutputBuffer(info, 20_000);
                if (slot < 0) continue;
                boolean picture = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                codec.releaseOutputBuffer(slot, picture);
                if (picture) outputPts = info.presentationTimeUs;
            }
        } catch (RuntimeException e) {
            if (!stopped) {
                renderFailure = e;
                unblockRead.run();
            }
        }
    }

    public boolean hasOutput() { return outputPts != Wire.NO_FRAME; }
    public long outputPts() { return outputPts; }
    public long renderedPts() { return renderedPts; }
    public long settledPts(long since, long now) {
        long required = inputPts;
        return required != Wire.NO_FRAME && outputPts >= required && now - Math.max(lastMovingFrameMs, since) >= 350
                ? required : Wire.NO_FRAME;
    }
    public void stop() { stopped = true; }
}

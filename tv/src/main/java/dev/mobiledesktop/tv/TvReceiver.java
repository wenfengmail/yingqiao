package dev.mobiledesktop.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.view.Surface;

import dev.mobiledesktop.link.AvcDecoder;
import dev.mobiledesktop.link.Scene;
import dev.mobiledesktop.link.Wire;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

final class TvReceiver {
    private static final String KEY = "mobile-desktop-tv-ec";
    static final String TRUST = "tv-trust", SECRET = "phone";

    interface Events {
        void waiting(boolean remembersPhone);
        CompletableFuture<Boolean> confirm(String code);
        void connected();
        void apps(List<App> apps);
        void desktop(Scene state);
        void desktopError(String error);
        void audioUnavailable();
        void state(int state);
        void ended(String message);
    }

    private record Input(int op, int first, int second) {}
    record App(String label, Bitmap icon) {}
    private final ArrayBlockingQueue<Input> pending = new ArrayBlockingQueue<>(64);
    private final AvcDecoder preview = new AvcDecoder();
    private final Events events;
    private final SharedPreferences trust;
    private final NsdManager discovery;
    private ServerSocket listener;
    private Socket handshake;
    private Wire.Channel video, control, audio;
    private volatile boolean stopped, ready;
    private volatile String videoFailure;

    TvReceiver(Context context, Events events) {
        this.events = events;
        trust = context.getSharedPreferences(TRUST, Context.MODE_PRIVATE);
        discovery = context.getSystemService(NsdManager.class);
    }

    void run(Surface surface) {
        String message = "连接已断开。";
        try (var server = new ServerSocket()) {
            var keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            if (!keys.containsAlias(KEY)) {
                var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
                generator.initialize(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                        // Conscrypt can pass an already-hashed TLS signature input to AndroidKeyStore.
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .build());
                generator.generateKeyPair();
            }
            var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(keys, null);
            var tls = SSLContext.getInstance("TLS");
            tls.init(manager.getKeyManagers(), null, null);
            synchronized (this) {
                if (stopped) return;
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(Wire.PORT));
                listener = server;
            }
            var certificate = (X509Certificate) keys.getCertificate(KEY);
            byte[] pin = Wire.pin(certificate);
            var registration = advertise(pin);
            try {
                events.waiting(trust.contains(SECRET));
                acceptPair(server, tls, pin);
            } finally {
                if (registration != null) discovery.unregisterService(registration);
            }
            server.close();
            if (stopped) return;
            events.connected();
            new Thread(() -> readVideo(surface), "md-tv-decode").start();
            if (audio != null) new Thread(this::readAudio, "md-tv-audio").start();
            controlLoop();
        } catch (SocketTimeoutException e) {
            android.util.Log.w("MobileDesktopTV", "TV_LINK_TIMEOUT");
            message = "连接超时，请在手机上重新连接。";
        } catch (Exception e) {
            if (!stopped) {
                android.util.Log.w("MobileDesktopTV", "TV_LINK_CLOSED " + e.getClass().getSimpleName());
                message = "连接结束：" + (videoFailure == null ? e.getClass().getSimpleName() : videoFailure);
            }
        } finally {
            boolean notify = !stopped;
            cancel();
            if (control != null) control.close();
            if (video != null) video.close();
            if (audio != null) audio.close();
            if (notify) events.ended(message);
        }
    }

    private NsdManager.RegistrationListener advertise(byte[] pin) {
        if (discovery == null) return null;
        var info = new NsdServiceInfo();
        info.setServiceName(deviceName());
        info.setServiceType(Wire.SERVICE_TYPE);
        info.setPort(Wire.PORT);
        info.setAttribute("id", Wire.keyId(pin));
        var listener = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) {}
            @Override public void onServiceUnregistered(NsdServiceInfo info) {}
            @Override public void onRegistrationFailed(NsdServiceInfo info, int error) {
                android.util.Log.w("MobileDesktopTV", "TV_DISCOVERY_REGISTER_FAILED " + error);
            }
            @Override public void onUnregistrationFailed(NsdServiceInfo info, int error) {}
        };
        discovery.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        return listener;
    }

    static String deviceName() { return Build.MODEL; }

    private void acceptPair(ServerSocket server, SSLContext tls, byte[] pin) throws IOException {
        long deadline = 0;
        InetAddress peer = null;
        boolean sound = false;
        while (!stopped && (control == null || video == null || (sound && audio == null))) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (deadline != 0 && remaining <= 0) throw new SocketTimeoutException();
            server.setSoTimeout(deadline == 0 ? 0 : (int) remaining);
            Socket raw = server.accept();
            Wire.Channel channel = null;
            boolean keep = false;
            try {
                synchronized (this) {
                    if (stopped) return;
                    handshake = raw;
                }
                channel = new Wire.Channel(tls, raw, false);
                int role = channel.readRole();
                String saved = trust.getString(SECRET, null);
                if (role == Wire.ENROLL) {
                    if (control == null && saved == null) {
                        try {
                            Wire.enrollTv(channel, pin, events::confirm, secret -> !stopped && trust.edit()
                                    .putString(SECRET, Base64.getEncoder().encodeToString(secret)).commit());
                        } catch (Exception ignored) {
                            // A canceled enrollment never permits starting a media session.
                        } finally {
                            if (!stopped) events.waiting(trust.contains(SECRET));
                        }
                    }
                    continue;
                }
                int expected = control == null ? Wire.CONTROL : video == null ? Wire.VIDEO : Wire.AUDIO;
                if ((deadline != 0 && SystemClock.elapsedRealtime() >= deadline)
                        || (peer != null && !peer.equals(raw.getInetAddress()))
                        || (role != expected && !(expected == Wire.CONTROL && role == Wire.CONTROL_WITH_AUDIO))
                        || saved == null || !channel.authenticates(Base64.getDecoder().decode(saved))) continue;
                channel.accept(role);
                synchronized (this) {
                    if (stopped) return;
                    if (expected == Wire.CONTROL) {
                        control = channel;
                        sound = role == Wire.CONTROL_WITH_AUDIO;
                        // A half-completed pair only holds the first connection briefly.
                        deadline = SystemClock.elapsedRealtime() + 2L * Wire.TIMEOUT;
                    } else if (expected == Wire.VIDEO) video = channel;
                    else audio = channel;
                    peer = raw.getInetAddress();
                    keep = true;
                }
            } catch (IOException ignored) {
                // No status or media is sent to an unpaired peer.
            } finally {
                synchronized (this) { handshake = null; }
                if (!keep) {
                    if (channel == null) raw.close(); else channel.close();
                }
            }
        }
    }

    private void readVideo(Surface surface) {
        try {
            // An empty desktop can legitimately send no pictures. Control heartbeats own liveness.
            video.timeout(0);
            preview.decode(video.in, surface, null, video::abort, true);
        } catch (Exception e) {
            if (!stopped) {
                android.util.Log.w("MobileDesktopTV", "TV_VIDEO_STOPPED " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
                if (!(e instanceof java.io.EOFException)) videoFailure = "TV 视频读取或解码失败";
            }
        } finally {
            control.abort(); // Let the session owner handle teardown.
        }
    }

    private void readAudio() {
        AudioTrack track = null;
        try {
            if (audio.in.readInt() != Wire.PCM) throw new IOException("PCM_CAPTURE_UNAVAILABLE");
            int channels = AudioFormat.CHANNEL_OUT_STEREO, encoding = AudioFormat.ENCODING_PCM_16BIT;
            var format = new AudioFormat.Builder().setSampleRate(Wire.PCM_RATE)
                    .setChannelMask(channels).setEncoding(encoding).build();
            int minimum = AudioTrack.getMinBufferSize(Wire.PCM_RATE, channels, encoding);
            if (minimum <= 0) throw new IOException("PCM_OUTPUT_UNAVAILABLE");
            track = new AudioTrack.Builder().setAudioFormat(format)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setBufferSizeInBytes(minimum).setTransferMode(AudioTrack.MODE_STREAM).build();
            track.play();
            boolean signal = false;
            byte[] packet = new byte[Wire.MAX_PCM];
            while (!stopped) {
                audio.in.readLong();
                int size = audio.in.readInt();
                if (size <= 0 || size > packet.length || size % 4 != 0) throw new IOException("INVALID_PCM_PACKET");
                audio.in.readFully(packet, 0, size);
                if (track.write(packet, 0, size, AudioTrack.WRITE_BLOCKING) != size) throw new IOException("PCM_OUTPUT_FAILED");
                if (!signal) {
                    for (int i = 1; i < size; i += 2) {
                        if (Math.abs((int) packet[i]) > 2) {
                            signal = true;
                            android.util.Log.i("MobileDesktopTV", "PCM_SIGNAL_WRITTEN");
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (!stopped) events.audioUnavailable();
        } finally {
            if (track != null) track.release();
            audio.abort();
        }
    }

    private void controlLoop() throws Exception {
        control.out.writeByte(Wire.APPS);
        control.out.writeLong(Wire.NO_FRAME);
        control.out.flush();
        int count = control.in.readInt();
        if (count < -1 || count > Wire.MAX_APPS) throw new IOException("INVALID_APP_CATALOG");
        if (count >= 0) {
            var apps = new ArrayList<App>(count);
            for (int i = 0; i < count; i++) {
                String label = control.in.readUTF();
                if (label.isEmpty() || label.length() > 128) throw new IOException("INVALID_APP_LABEL");
                int size = control.in.readUnsignedShort();
                if (size > Wire.MAX_ICON) throw new IOException("INVALID_APP_ICON");
                Bitmap icon = null;
                if (size != 0) {
                    byte[] data = new byte[size];
                    control.in.readFully(data);
                    var dimensions = new BitmapFactory.Options();
                    dimensions.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(data, 0, size, dimensions);
                    if (dimensions.outWidth == Wire.ICON_SIZE && dimensions.outHeight == Wire.ICON_SIZE) {
                        icon = BitmapFactory.decodeByteArray(data, 0, size);
                    }
                }
                apps.add(new App(label, icon));
            }
            events.apps(apps);
        }
        int previous = 0;
        Scene previousDesktop = null;
        while (!stopped) {
            Input command = pending.poll();
            control.out.writeByte(command == null ? Wire.STATE : command.op());
            control.out.writeLong(preview.renderedPts());
            if (command != null) {
                if (command.op() == Wire.TAP) {
                    control.out.writeInt(command.first());
                    control.out.writeInt(command.second());
                } else if (command.op() == Wire.DESKTOP) {
                    control.timeout(18_000);
                    control.out.writeByte(command.first());
                    control.out.writeInt(command.second());
                } else {
                    control.out.writeByte(command.first());
                }
            }
            control.out.flush();
            int reply = control.in.readUnsignedByte();
            if (command != null && command.op() == Wire.DESKTOP) {
                if (reply != Wire.DESKTOP_RESULT) throw new IOException("INVALID_DESKTOP_RESPONSE");
                String error = control.in.readUTF();
                if (!error.isEmpty()) events.desktopError(error);
                control.timeout(Wire.TIMEOUT);
                continue;
            }
            if (command == null && reply == Wire.ENDED) {
                events.ended(null);
                cancel();
                return;
            }
            if (command == null && reply != Wire.WAITING && reply != Wire.READY
                    || command != null && reply != Wire.SENT && reply != Wire.REJECTED) {
                throw new IOException("INVALID_CONTROL_RESPONSE");
            }
            if (reply == Wire.WAITING || reply == Wire.READY) ready = reply == Wire.READY;
            if (command == null && count >= 0) {
                var desktop = Wire.readScene(control.in, count);
                if (desktop.frame() > preview.renderedPts()) {
                    desktop = desktop.keepWindowLayout(previousDesktop == null ? Scene.EMPTY : previousDesktop);
                }
                if (!desktop.equals(previousDesktop)) events.desktop(desktop);
                previousDesktop = desktop;
            }
            if (reply != previous) events.state(reply);
            previous = reply;
            if (command == null) Thread.sleep(16);
        }
    }

    void tap(int x, int y) {
        if (ready && !stopped) pending.offer(new Input(Wire.TAP, x, y));
    }

    void media(int action) {
        if (ready && !stopped) pending.offer(new Input(Wire.MEDIA, action, 0));
    }

    void desktop(int action, int argument) {
        if (!stopped) pending.offer(new Input(Wire.DESKTOP, action, argument));
    }

    synchronized void cancel() {
        if (stopped) return;
        stopped = true;
        ready = false;
        preview.stop();
        pending.clear();
        try { if (listener != null) listener.close(); } catch (IOException ignored) {}
        try { if (handshake != null) handshake.close(); } catch (IOException ignored) {}
        if (control != null) control.abort();
        if (video != null) video.abort();
        if (audio != null) audio.abort();
    }
}

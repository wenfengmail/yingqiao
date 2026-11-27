package dev.mobiledesktop.link;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;

/** Versioned, one-session TV transport. No Android task handles or raw control messages cross it. */
public final class Wire {
    private Wire() {}

    public static final int PORT = 43962, WIDTH = 1920, HEIGHT = 1080;
    public static final int VIDEO = 1, CONTROL = 2, STATE = 1, TAP = 2;
    public static final int AUDIO = 3, CONTROL_WITH_AUDIO = 4;
    public static final int ENROLL = 5, APPROVAL_MS = 45_000;
    public static final String SERVICE_TYPE = "_mobile-desktop._tcp.";
    public static final int PCM = 0x00726177, PCM_RATE = 48000, MAX_PCM = 16384;
    public static final int WAITING = 1, READY = 2, SENT = 3, REJECTED = 4, ENDED = 7;
    public static final int APPS = 3, MEDIA = 5, MAX_APPS = 256;
    public static final int ICON_SIZE = 64, MAX_ICON = 20_480;
    public static final int PLAY_PAUSE = 1, PLAY = 2, PAUSE = 3, BACK_10 = 4, FORWARD_10 = 5;
    public static final int DESKTOP = 6, DESKTOP_RESULT = 6;
    public static final int CLOSE_WINDOW = 1, EXPAND_WINDOW = 2, CYCLE_WINDOW = 3, ACTIVATE_WINDOW = 4,
            RESTORE_WINDOW = 5, WINDOW_CARDS = 6, RETURN = 8, MOVE = 9, CLICK = 10,
            ASK_END = 11, CANCEL_END = 12, END_SESSION = 13, SLEEP = 14, WAKE = 15, PHONE_FOREGROUND = 16,
            MINIMIZE_WINDOW = 17;
    public static final int PAD_MOVE = 0, PAD_TAP = 1, PAD_DOWN = 2, PAD_DRAG = 3, PAD_UP = 4;
    public static final int PAD_CONTEXT = 5, PAD_SCROLL = 6, PAD_ZOOM_START = 7, PAD_ZOOM = 8, PAD_ZOOM_END = 9,
            PAD_CANCEL = 10, PAD_SCROLL_START = 12, PAD_SCROLL_END = 13, ZOOM_UNIT = 1000;
    public static final int TIMEOUT = 5000;
    public static final long NO_FRAME = -1;
    private static final int MAGIC = 0x4d445408, PIN_BYTES = 20, CODE_BYTES = 16, NONCE_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record App(String label, byte[] icon) {}

    public static void writeScene(Scene scene, DataOutputStream out) throws IOException { scene.write(out); }
    public static Scene readScene(DataInputStream in, int count) throws IOException { return Scene.read(in, count); }

    private static byte[] random(int bytes) {
        byte[] result = new byte[bytes];
        RANDOM.nextBytes(result);
        return result;
    }

    public static byte[] pin(X509Certificate certificate) {
        try {
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256")
                    .digest(certificate.getPublicKey().getEncoded()), PIN_BYTES);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String encodePair(byte[] pin, byte[] code) {
        byte[] pair = Arrays.copyOf(pin, PIN_BYTES + CODE_BYTES);
        System.arraycopy(code, 0, pair, PIN_BYTES, CODE_BYTES);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(pair);
    }

    public static String keyId(byte[] pin) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(pin);
    }

    public static String savedKeyId(String encoded) {
        if (encoded == null || !encoded.matches("[A-Za-z0-9_-]{48}")) return "";
        return keyId(Arrays.copyOf(Base64.getUrlDecoder().decode(encoded), PIN_BYTES));
    }

    public static boolean isAddress(String host) {
        return host != null && host.length() <= 15
                && host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")
                && Arrays.stream(host.split("\\.")).allMatch(part -> Integer.parseInt(part) <= 255);
    }

    public static final class Pair {
        private final String host;
        private final byte[] pin, code;

        public Pair(String host, String encoded) {
            if (!isAddress(host) || encoded == null || !encoded.matches("[A-Za-z0-9_-]{48}")) {
                throw new IllegalArgumentException("INVALID_TV_PAIRING");
            }
            byte[] bytes = Base64.getUrlDecoder().decode(encoded);
            this.host = host;
            pin = Arrays.copyOf(bytes, PIN_BYTES);
            code = Arrays.copyOfRange(bytes, PIN_BYTES, bytes.length);
        }

        public Channel connect(int role) throws Exception {
            Channel channel = openPinned(host, pin);
            boolean ok = false;
            try {
                channel.hello(role);
                channel.out.write(code);
                channel.out.flush();
                if (channel.readRole() != role) {
                    throw new IOException("TV_PAIRING_REJECTED");
                }
                ok = true;
                return channel;
            } finally {
                if (!ok) channel.close();
            }
        }
    }

    private static Channel openPinned(String host, byte[] expected) throws Exception {
        if (!isAddress(host) || expected.length != PIN_BYTES) throw new IOException("INVALID_TV_ADDRESS");
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new X509TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException { throw new CertificateException("CLIENT_CERT_NOT_USED"); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0 || !MessageDigest.isEqual(expected, pin(chain[0]))) {
                    throw new CertificateException("TV_KEY_MISMATCH");
                }
                chain[0].checkValidity();
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, PORT), TIMEOUT);
            return new Channel(tls, raw, true);
        } catch (Exception e) {
            raw.close();
            throw e;
        }
    }

    private static byte[] digest(int domain, byte[] pin, byte[]... values) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        hash.update((byte) domain);
        hash.update(pin);
        for (byte[] value : values) hash.update(value);
        return hash.digest();
    }

    private static String comparison(byte[] pin, byte[] tv, byte[] phone) throws Exception {
        long number = Integer.toUnsignedLong(java.nio.ByteBuffer.wrap(digest(2, pin, tv, phone)).getInt());
        return String.format(Locale.ROOT, "%06d", number % 1_000_000);
    }

    public static String enroll(String host, String id, Predicate<String> confirm) throws Exception {
        byte[] key = Base64.getUrlDecoder().decode(id);
        try (Channel channel = openPinned(host, key)) {
            channel.hello(ENROLL);
            channel.out.flush();
            byte[] commitment = channel.readBytes(NONCE_BYTES);
            byte[] phone = random(NONCE_BYTES);
            channel.out.write(phone);
            channel.out.flush();
            byte[] tv = channel.readBytes(NONCE_BYTES);
            if (!MessageDigest.isEqual(commitment, digest(1, key, tv))) throw new IOException("TV_COMMITMENT_MISMATCH");
            channel.timeout(APPROVAL_MS);
            boolean accepted = confirm.test(comparison(key, tv, phone));
            channel.out.writeBoolean(accepted);
            channel.out.flush();
            if (!accepted || !channel.in.readBoolean()) return null;
            return encodePair(key, channel.readBytes(CODE_BYTES));
        }
    }

    public static void enrollTv(Channel channel, byte[] pin, Function<String, CompletableFuture<Boolean>> confirm,
                                Predicate<byte[]> persist) throws Exception {
        byte[] tv = random(NONCE_BYTES);
        // Commit before receiving the phone nonce; the code is bound to this TLS identity.
        channel.out.write(digest(1, pin, tv));
        channel.out.flush();
        byte[] phone = channel.readBytes(NONCE_BYTES);
        channel.out.write(tv);
        channel.out.flush();
        channel.timeout(APPROVAL_MS);
        var decision = confirm.apply(comparison(pin, tv, phone));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(APPROVAL_MS);
        boolean accepted = channel.in.readBoolean() && decision.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        byte[] secret = accepted ? random(CODE_BYTES) : null;
        accepted = secret != null && persist.test(secret);
        channel.out.writeBoolean(accepted);
        if (accepted) channel.out.write(secret);
        channel.out.flush();
    }

    public static final class Channel implements AutoCloseable {
        private final Socket raw;
        private final SSLSocket tls;
        public final DataInputStream in;
        public final DataOutputStream out;

        public Channel(SSLContext context, Socket raw, boolean client) throws IOException {
            this.raw = raw;
            raw.setTcpNoDelay(true);
            tls = (SSLSocket) context.getSocketFactory().createSocket(
                    raw, raw.getInetAddress().getHostAddress(), raw.getPort(), true);
            tls.setUseClientMode(client);
            tls.setEnabledProtocols(Arrays.stream(tls.getSupportedProtocols())
                    .filter(p -> p.equals("TLSv1.2") || p.equals("TLSv1.3")).toArray(String[]::new));
            tls.setSoTimeout(TIMEOUT);
            tls.startHandshake();
            in = new DataInputStream(new BufferedInputStream(tls.getInputStream(), 65536));
            out = new DataOutputStream(new BufferedOutputStream(tls.getOutputStream(), 65536));
        }

        public int readRole() throws IOException {
            if (in.readInt() != MAGIC) throw new IOException("UNSUPPORTED_TV_PROTOCOL");
            return in.readUnsignedByte();
        }

        public boolean authenticates(byte[] code) throws IOException {
            return MessageDigest.isEqual(readBytes(CODE_BYTES), code);
        }

        private byte[] readBytes(int length) throws IOException {
            byte[] value = new byte[length];
            in.readFully(value);
            return value;
        }

        public void accept(int role) throws IOException {
            hello(role);
            out.flush();
        }

        private void hello(int role) throws IOException {
            out.writeInt(MAGIC);
            out.writeByte(role);
        }

        public void timeout(int ms) throws IOException { tls.setSoTimeout(ms); }

        /** Cancels I/O without writing TLS records. Safe for lifecycle callbacks. */
        public void abort() {
            try { raw.close(); } catch (IOException ignored) {}
        }

        /** Releases the TLS engine. Call only from a network worker. */
        @Override public void close() {
            abort();
            try { tls.close(); } catch (IOException ignored) {}
        }
    }
}

package dev.wearabletranslator;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.SocketFactory;

/**
 * Connects phones on the same Wi-Fi or hotspot, without a server. The QR code carries the first
 * phone's address and a secret made for this room. Both sides prove that they know the secret, and
 * everything they send is encrypted with keys made from it.
 */
final class Wifi {
    /** Someone who scans the code with an ordinary camera finds the app there. */
    private static final String PAGE = "https://github.com/r3tr0devilz/wearable-translator/releases#join=";
    private static final int SECRET_BYTES = 16;
    private static final int NONCE_BYTES = 16;
    private static final int TAG_BYTES = 16;
    private static final int MAX_FRAME = 16_384;
    private static final int CONNECT_MS = 2500;
    private static final int GREETING_MS = 5000;
    private static final int PING_MS = 5000;
    /** Without any sign of life for this long, the other phone is gone. */
    private static final int SILENCE_MS = 20_000;

    private Wifi() {}

    /** What the QR code says. */
    record Invite(List<String> addresses, int port, byte[] secret) {
        static byte[] newSecret() {
            return random(SECRET_BYTES);
        }

        String link() {
            return PAGE + port + "/" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
                    + "/" + String.join(",", addresses);
        }

        /** Null if this is some other text. Only accepts addresses inside a local network. */
        static Invite parse(String text) {
            if (text == null || !text.startsWith(PAGE)) return null;
            String[] parts = text.substring(PAGE.length()).split("/", -1);
            if (parts.length != 3) return null;
            try {
                int port = Integer.parseInt(parts[0]);
                byte[] secret = Base64.getUrlDecoder().decode(parts[1]);
                List<String> addresses = List.of(parts[2].split(",", -1));
                if (port < 1 || port > 65535 || secret.length != SECRET_BYTES || addresses.size() > 8) return null;
                for (String address : addresses) if (!local(address)) return null;
                return new Invite(addresses, port, secret);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        private static boolean local(String address) {
            String[] numbers = address.split("\\.", -1);
            if (numbers.length != 4) return false;
            byte[] raw = new byte[4];
            for (int i = 0; i < 4; i++) {
                if (!numbers[i].matches("[0-9]{1,3}") || Integer.parseInt(numbers[i]) > 255) return false;
                raw[i] = (byte) Integer.parseInt(numbers[i]);
            }
            try {
                InetAddress ip = InetAddress.getByAddress(raw);
                return ip.isSiteLocalAddress() || ip.isLoopbackAddress();
            } catch (java.net.UnknownHostException e) {
                return false;
            }
        }
    }

    /** This phone's addresses on Wi-Fi and on its own hotspot. `not` names the mobile connections. */
    static List<String> addresses(Set<String> not) {
        List<String> found = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint() || not.contains(n.getName())
                        || n.getName().matches("(rmnet|ccmni|pdp|v4-|dummy).*")) continue;
                for (InetAddress ip : Collections.list(n.getInetAddresses())) {
                    if (ip instanceof Inet4Address && ip.isSiteLocalAddress()) found.add(ip.getHostAddress());
                }
            }
        } catch (java.net.SocketException | NullPointerException e) {
            // no network at all
        }
        Collections.sort(found);
        return found.subList(0, Math.min(8, found.size()));
    }

    /** Lets phones in that know the secret, until the door is closed. */
    static ServerSocket open() throws IOException {
        return new ServerSocket(0);
    }

    static void host(ServerSocket door, byte[] secret, Consumer<Room.Link> onPhone, Runnable onEnded) {
        Semaphore greeting = new Semaphore(8);
        new Thread(() -> {
            try {
                while (true) {
                    Socket socket = door.accept();
                    if (!greeting.tryAcquire()) {
                        close(socket);
                        continue;
                    }
                    new Thread(() -> {
                        Room.Link link = null;
                        try {
                            link = new Link(socket, secret, true);
                        } catch (IOException e) {
                            close(socket);  // not one of us
                        } finally {
                            greeting.release();
                        }
                        if (link != null) onPhone.accept(link);
                    }, "greeting").start();
                }
            } catch (IOException e) {
                onEnded.run();
            }
        }, "door").start();
    }

    /** Takes a few seconds, so not on the main thread. Tries every way to every address. */
    static Room.Link join(Invite invite, List<SocketFactory> ways) throws IOException {
        IOException last = null;
        for (SocketFactory way : ways) {
            for (String address : invite.addresses()) {
                Socket socket = null;
                try {
                    socket = way.createSocket();
                    socket.connect(new InetSocketAddress(address, invite.port()), CONNECT_MS);
                    return new Link(socket, invite.secret(), false);
                } catch (IOException e) {
                    if (socket != null) close(socket);
                    last = e;
                }
            }
        }
        throw new IOException("Could not reach the room. Use the same Wi-Fi as the phone that shows the code, "
                + "or its hotspot, and check that the code is still on its screen", last);
    }

    private static void close(Closeable what) {
        try {
            what.close();
        } catch (IOException e) {
            // closed already
        }
    }

    private static byte[] random(int bytes) {
        byte[] random = new byte[bytes];
        new SecureRandom().nextBytes(random);
        return random;
    }

    /** An encrypted connection. Every piece is numbered, so none can be changed, repeated or left out. */
    private static final class Link implements Room.Link {
        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;
        private final SecretKeySpec readKey;
        private final SecretKeySpec writeKey;
        private long read;
        private long written;
        private final ScheduledExecutorService pings = Executors.newSingleThreadScheduledExecutor();

        Link(Socket socket, byte[] secret, boolean host) throws IOException {
            this.socket = socket;
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(GREETING_MS);
                in = new DataInputStream(socket.getInputStream());
                out = socket.getOutputStream();
                byte[] mine = random(NONCE_BYTES), theirs = new byte[NONCE_BYTES];
                out.write(mine);
                out.flush();
                in.readFully(theirs);
                byte[] both = ByteBuffer.allocate(2 * NONCE_BYTES).put(host ? theirs : mine)
                        .put(host ? mine : theirs).array();
                SecretKeySpec fromHost = key(secret, 'h', both), fromGuest = key(secret, 'g', both);
                readKey = host ? fromGuest : fromHost;
                writeKey = host ? fromHost : fromGuest;
                send(new byte[0], 0, 0);  // proves that this side knows the secret
                if (receive().length != 0) throw new IOException("unexpected greeting");
                socket.setSoTimeout(SILENCE_MS);
            } catch (IOException | RuntimeException e) {
                pings.shutdownNow();
                throw e;
            }
            pings.scheduleWithFixedDelay(() -> {
                try {
                    send(new byte[0], 0, 0);
                } catch (IOException e) {
                    close();
                }
            }, PING_MS, PING_MS, TimeUnit.MILLISECONDS);
        }

        private static SecretKeySpec key(byte[] secret, char direction, byte[] nonces) throws IOException {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                mac.update((byte) direction);
                return new SecretKeySpec(mac.doFinal(nonces), "AES");
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        private static byte[] crypt(int mode, SecretKeySpec key, long number, byte[] data, int from, int length)
                throws IOException {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8,
                        ByteBuffer.allocate(12).putInt(0).putLong(number).array()));
                return cipher.doFinal(data, from, length);
            } catch (GeneralSecurityException e) {
                throw new IOException("not from this room", e);
            }
        }

        private synchronized void send(byte[] data, int from, int length) throws IOException {
            byte[] secret = crypt(Cipher.ENCRYPT_MODE, writeKey, written++, data, from, length);
            out.write(ByteBuffer.allocate(4 + secret.length).putInt(secret.length).put(secret).array());
            out.flush();
        }

        private byte[] receive() throws IOException {
            int length = in.readInt();
            if (length < TAG_BYTES || length > MAX_FRAME + TAG_BYTES) throw new IOException("bad length");
            byte[] secret = new byte[length];
            in.readFully(secret);
            return crypt(Cipher.DECRYPT_MODE, readKey, read++, secret, 0, length);
        }

        @Override public InputStream input() {
            return new InputStream() {
                private byte[] ready = new byte[0];
                private int at;

                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override public int read(byte[] to, int from, int length) throws IOException {
                    if (length == 0) return 0;
                    while (at == ready.length) {  // skips pings, which are empty
                        ready = receive();
                        at = 0;
                    }
                    int count = Math.min(length, ready.length - at);
                    System.arraycopy(ready, at, to, from, count);
                    at += count;
                    return count;
                }
            };
        }

        @Override public OutputStream output() {
            return new OutputStream() {
                @Override public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override public void write(byte[] data, int from, int length) throws IOException {
                    for (int at = 0; at < length; at += MAX_FRAME) {
                        send(data, from + at, Math.min(MAX_FRAME, length - at));
                    }
                }
            };
        }

        @Override public void close() {
            pings.shutdownNow();
            Wifi.close(socket);
        }
    }
}

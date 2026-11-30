package be.local.bambustatus;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLSocket;

/**
 * Reads the chamber camera of a P1P / P1S (and A1 / A1 mini) in LAN mode: a TLS socket on
 * port 6000 that streams one JPEG per frame after an 80-byte auth packet. Read-only:
 * the auth packet is the only thing ever written to the socket.
 */
public class CameraClient {

    public interface Listener {
        void onCameraFrame(Bitmap frame);
        void onCameraStatus(String text);
    }

    private static final int PORT = 6000;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    /** P1 frame rate is about 1 fps or lower; treat a much longer silence as a dead connection. */
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int RECONNECT_DELAY_MS = 3000;
    private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    private final String ip;
    private final String accessCode;
    private final Listener listener;
    private volatile boolean stopped = false;
    private volatile Socket socket;
    private Thread thread;

    public CameraClient(String ip, String accessCode, Listener listener) {
        this.ip = ip.trim();
        this.accessCode = accessCode.trim();
        this.listener = listener;
    }

    public void start() {
        thread = new Thread(this::loop, "camera");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        stopped = true;
        closeSocket(); // unblocks a pending read
        if (thread != null) thread.interrupt();
    }

    private void loop() {
        while (!stopped) {
            try {
                listener.onCameraStatus("Camera: connecting…");
                streamOnce();
            } catch (Exception e) {
                if (stopped) break;
                listener.onCameraStatus("Camera: " + describe(e) + ", retrying…");
            } finally {
                closeSocket();
            }
            if (stopped) break;
            try {
                Thread.sleep(RECONNECT_DELAY_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void streamOnce() throws Exception {
        Socket raw = new Socket();
        socket = raw;
        raw.connect(new InetSocketAddress(ip, PORT), CONNECT_TIMEOUT_MS);
        raw.setSoTimeout(READ_TIMEOUT_MS);
        // Self-signed printer certificate: trust it as-is. Raw SSLSockets do no hostname check.
        SSLSocket tls = (SSLSocket) PrinterClient.trustAllFactory().createSocket(raw, ip, PORT, true);
        socket = tls;
        if (stopped) return;
        tls.startHandshake();

        OutputStream out = tls.getOutputStream();
        out.write(authPacket(accessCode));
        out.flush();

        DataInputStream in = new DataInputStream(tls.getInputStream());
        byte[] header = new byte[16];
        boolean gotFrame = false;
        while (!stopped) {
            in.readFully(header);
            int size = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (size <= 0 || size > MAX_FRAME_BYTES) {
                throw new IOException("bad frame size " + size);
            }
            byte[] jpeg = new byte[size];
            in.readFully(jpeg);
            if (!isJpeg(jpeg)) continue;
            Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (bmp == null || stopped) continue;
            if (!gotFrame) {
                gotFrame = true;
                listener.onCameraStatus(null);
            }
            listener.onCameraFrame(bmp);
        }
    }

    /** 4 LE uint32s (0x40, 0x3000, 0, 0), "bblp" padded to 32 bytes, access code padded to 32 bytes. */
    static byte[] authPacket(String accessCode) {
        ByteBuffer b = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x40).putInt(0x3000).putInt(0).putInt(0);
        b.put(padded("bblp", 32));
        b.put(padded(accessCode, 32));
        return b.array();
    }

    private static byte[] padded(String s, int len) {
        byte[] out = new byte[len];
        byte[] src = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(src, 0, out, 0, Math.min(src.length, len));
        return out;
    }

    private static boolean isJpeg(byte[] d) {
        int n = d.length;
        return n >= 4 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8
                && (d[n - 2] & 0xFF) == 0xFF && (d[n - 1] & 0xFF) == 0xD9;
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String describe(Throwable e) {
        if (e instanceof java.io.EOFException) return "stream closed (wrong access code?)";
        if (e instanceof java.net.SocketTimeoutException) return "no frames";
        String msg = e.getMessage();
        return msg != null ? msg : e.getClass().getSimpleName();
    }
}

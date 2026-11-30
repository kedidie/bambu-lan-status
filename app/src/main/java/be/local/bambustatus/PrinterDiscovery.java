package be.local.bambustatus;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Finds Bambu Lab printers on the local network from their SSDP-style announcements:
 * UDP broadcasts on port 2021, multicast 239.255.255.250:1990, and replies to an
 * M-SEARCH we send to that multicast group. Only listens and sends M-SEARCH; it never
 * talks to the printers otherwise.
 */
public class PrinterDiscovery {

    public static class Printer {
        public final String ip, serial, name, model, connect;

        Printer(String ip, String serial, String name, String model, String connect) {
            this.ip = ip;
            this.serial = serial;
            this.name = name;
            this.model = model;
            this.connect = connect;
        }

        /** Friendly name for the DevModel code, or the code itself. */
        public String modelName() {
            switch (model) {
                case "C11": return "P1P";
                case "C12": return "P1S";
                case "C13": return "X1E";
                case "BL-P001": return "X1 Carbon";
                case "BL-P002": return "X1";
                case "N1": return "A1 mini";
                case "N2S": return "A1";
                default: return model.isEmpty() ? "Unknown model" : model;
            }
        }
    }

    public interface Listener {
        /** A new printer, or a known one whose IP changed. Background thread. */
        void onPrinterFound(Printer printer);
        /** Scan ended (timeout or stop()). Background thread; not called after stop(). */
        void onDiscoveryFinished(int count);
    }

    private static final String GROUP = "239.255.255.250";
    private static final int MULTICAST_PORT = 1990;
    private static final int BROADCAST_PORT = 2021;
    private static final String SEARCH_TARGET = "urn:bambulab-com:device:3dprinter:1";
    private static final int SEARCH_INTERVAL_MS = 3000;

    private final Context context;
    private final Listener listener;
    private final Map<String, String> seen = new HashMap<>(); // serial -> ip
    private volatile boolean stopped = false;
    private WifiManager.MulticastLock lock;
    private DatagramSocket broadcastSocket;
    private MulticastSocket multicastSocket;
    private Thread controller;

    public PrinterDiscovery(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    /** Scans for {@code durationMs}, then calls onDiscoveryFinished (unless stopped first). */
    public void start(long durationMs) {
        controller = new Thread(() -> run(durationMs), "discovery");
        controller.setDaemon(true);
        controller.start();
    }

    public void stop() {
        stopped = true;
        if (controller != null) controller.interrupt();
        closeAll();
    }

    private void run(long durationMs) {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                lock = wifi.createMulticastLock("bambu-discovery");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            openSockets();
            if (broadcastSocket != null) startReceiver(broadcastSocket, "discovery-2021");
            if (multicastSocket != null) startReceiver(multicastSocket, "discovery-1990");

            long end = System.currentTimeMillis() + durationMs;
            while (!stopped && System.currentTimeMillis() < end) {
                sendSearch();
                Thread.sleep(Math.min(SEARCH_INTERVAL_MS, Math.max(1, end - System.currentTimeMillis())));
            }
        } catch (InterruptedException ignored) {
        } finally {
            boolean wasStopped = stopped;
            stopped = true;
            closeAll();
            if (!wasStopped) {
                int n;
                synchronized (seen) {
                    n = seen.size();
                }
                listener.onDiscoveryFinished(n);
            }
        }
    }

    private void openSockets() {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(BROADCAST_PORT));
            broadcastSocket = s;
        } catch (Exception ignored) {
            // port busy: the multicast socket and M-SEARCH replies still work
        }
        try {
            MulticastSocket m = new MulticastSocket(null);
            m.setReuseAddress(true);
            m.bind(new InetSocketAddress(MULTICAST_PORT));
            m.setTimeToLive(4);
            m.joinGroup(new InetSocketAddress(InetAddress.getByName(GROUP), 0), wifiInterface());
            multicastSocket = m;
        } catch (Exception ignored) {
        }
        if (multicastSocket == null) {
            // Couldn't bind 1990: use an ephemeral port so we can at least send M-SEARCH and get unicast replies.
            try {
                MulticastSocket m = new MulticastSocket();
                m.setTimeToLive(4);
                multicastSocket = m;
            } catch (Exception ignored) {
            }
        }
    }

    /** The Wi-Fi interface (wlan*), if any; null lets the OS choose. */
    private static NetworkInterface wifiInterface() {
        try {
            java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface ni = all.nextElement();
                if (ni.isUp() && !ni.isLoopback() && ni.supportsMulticast()
                        && ni.getName().startsWith("wlan")) {
                    return ni;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void sendSearch() {
        MulticastSocket m = multicastSocket;
        if (m == null) return;
        String msg = "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + GROUP + ":" + MULTICAST_PORT + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 3\r\n"
                + "ST: " + SEARCH_TARGET + "\r\n"
                + "\r\n";
        byte[] data = msg.getBytes(StandardCharsets.US_ASCII);
        try {
            m.send(new DatagramPacket(data, data.length, InetAddress.getByName(GROUP), MULTICAST_PORT));
        } catch (Exception ignored) {
        }
    }

    private void startReceiver(DatagramSocket socket, String name) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (!stopped) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    handle(new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8),
                            p.getAddress());
                } catch (Exception e) {
                    if (stopped || socket.isClosed()) break;
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private void handle(String text, InetAddress from) {
        Printer p = parse(text, from);
        if (p == null || stopped) return;
        synchronized (seen) {
            if (p.ip.equals(seen.get(p.serial))) return;
            seen.put(p.serial, p.ip);
        }
        listener.onPrinterFound(p);
    }

    /** Parses one announcement / M-SEARCH reply. Returns null for anything that isn't a Bambu printer. */
    static Printer parse(String text, InetAddress from) {
        if (text.startsWith("M-SEARCH")) return null; // our own (or someone else's) search
        Map<String, String> h = new HashMap<>();
        for (String line : text.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            h.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
        }
        String serial = h.getOrDefault("usn", "");
        String model = h.getOrDefault("devmodel.bambu.com", "");
        String target = h.getOrDefault("nt", h.getOrDefault("st", ""));
        if (serial.isEmpty()) return null;
        if (model.isEmpty() && !target.toLowerCase(Locale.ROOT).contains("bambulab")) return null;

        // USN is normally the bare serial; strip SSDP-style decorations just in case.
        if (serial.regionMatches(true, 0, "uuid:", 0, 5)) serial = serial.substring(5);
        int dbl = serial.indexOf("::");
        if (dbl >= 0) serial = serial.substring(0, dbl);
        serial = serial.trim().toUpperCase(Locale.ROOT);
        if (serial.isEmpty()) return null;

        String ip = hostOf(h.getOrDefault("location", ""));
        if (ip.isEmpty() && from != null) ip = from.getHostAddress();
        if (ip == null || ip.isEmpty()) return null;

        String name = h.getOrDefault("devname.bambu.com", "");
        if (name.isEmpty()) name = serial;
        return new Printer(ip, serial, name, model, h.getOrDefault("devconnect.bambu.com", ""));
    }

    /** "192.168.1.5", "http://192.168.1.5:80/x" -> "192.168.1.5". */
    private static String hostOf(String location) {
        String s = location.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.trim();
    }

    private synchronized void closeAll() {
        if (broadcastSocket != null) {
            broadcastSocket.close();
            broadcastSocket = null;
        }
        if (multicastSocket != null) {
            multicastSocket.close();
            multicastSocket = null;
        }
        if (lock != null) {
            try {
                if (lock.isHeld()) lock.release();
            } catch (Exception ignored) {
            }
            lock = null;
        }
    }
}

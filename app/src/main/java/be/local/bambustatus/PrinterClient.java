package be.local.bambustatus;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Talks to a Bambu Lab printer in LAN mode over its local MQTT broker,
 * the same way Bambu Studio's Device tab does. Read-only: it only
 * subscribes to reports and asks for a full status dump ("pushall").
 */
public class PrinterClient implements MqttCallbackExtended {

    public interface Listener {
        void onConnectionStatus(String text, boolean connected);
        void onReport(JSONObject message);
    }

    private final String ip;
    private final String serial;
    private final String accessCode;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private MqttClient mqtt;
    private volatile boolean stopped = false;

    public PrinterClient(String ip, String serial, String accessCode, Listener listener) {
        this.ip = ip.trim();
        this.serial = serial.trim().toUpperCase();
        this.accessCode = accessCode.trim();
        this.listener = listener;
    }

    public void start() {
        run(() -> {
            try {
                listener.onConnectionStatus("Connecting to " + ip + "…", false);
                mqtt = new MqttClient("ssl://" + ip + ":8883",
                        "android-" + UUID.randomUUID().toString().substring(0, 8),
                        new MemoryPersistence());
                mqtt.setCallback(this);

                MqttConnectOptions o = new MqttConnectOptions();
                o.setUserName("bblp");
                o.setPassword(accessCode.toCharArray());
                o.setSocketFactory(trustAllFactory());
                o.setHttpsHostnameVerificationEnabled(false);
                o.setAutomaticReconnect(true);
                o.setCleanSession(true);
                o.setConnectionTimeout(10);
                o.setKeepAliveInterval(30);
                o.setMaxInflight(50);
                mqtt.connect(o);
            } catch (Exception e) {
                if (!stopped) listener.onConnectionStatus("Couldn't connect: " + describe(e), false);
            }
        });
    }

    /** Ask the printer to send its complete current state. */
    public void requestFullStatus() {
        run(() -> {
            try {
                if (mqtt == null || !mqtt.isConnected()) return;
                String body = "{\"pushing\":{\"sequence_id\":\"0\",\"command\":\"pushall\"}}";
                MqttMessage m = new MqttMessage(body.getBytes(StandardCharsets.UTF_8));
                m.setQos(0);
                mqtt.publish("device/" + serial + "/request", m);
            } catch (Exception ignored) {
            }
        });
    }

    public void stop() {
        stopped = true;
        run(() -> {
            try {
                if (mqtt != null) {
                    if (mqtt.isConnected()) mqtt.disconnectForcibly(500, 1000);
                    mqtt.close(true);
                }
            } catch (Exception ignored) {
            }
        });
        worker.shutdown();
    }

    // ---- MQTT callbacks (run on Paho's thread; never block here) ----

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        if (stopped) return;
        run(() -> {
            try {
                mqtt.subscribe("device/" + serial + "/report", 0);
                listener.onConnectionStatus("Connected", true);
            } catch (Exception e) {
                listener.onConnectionStatus("Subscribe failed (check serial number): " + describe(e), false);
            }
        });
        requestFullStatus();
    }

    @Override
    public void connectionLost(Throwable cause) {
        if (!stopped) listener.onConnectionStatus("Connection lost, reconnecting…", false);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        if (stopped) return;
        try {
            listener.onReport(new JSONObject(new String(message.getPayload(), StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
    }

    // ---- helpers ----

    private void run(Runnable r) {
        try {
            worker.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // client already stopped
        }
    }

    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String msg = root.getMessage();
        if (msg == null || msg.isEmpty()) msg = e.getMessage();
        if (msg != null && (msg.contains("Not authorized") || msg.contains("Bad user name or password")))
            return "wrong access code";
        return msg != null ? msg : root.getClass().getSimpleName();
    }

    /** The printer uses a self-signed certificate, so on the LAN we accept it as-is (Bambu Studio does the same). */
    static SSLSocketFactory trustAllFactory() throws Exception {
        TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext ctx = SSLContext.getInstance("TLSv1.2");
        ctx.init(null, trustAll, new SecureRandom());
        return ctx.getSocketFactory();
    }
}

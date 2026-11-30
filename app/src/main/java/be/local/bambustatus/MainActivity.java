package be.local.bambustatus;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

public class MainActivity extends Activity implements PrinterClient.Listener {

    private SharedPreferences prefs;
    private PrinterClient client;
    private CameraClient camera;
    private PrinterDiscovery discovery;
    /** Bumped whenever the camera / discovery is replaced, so late callbacks from old ones are dropped. */
    private int cameraGen = 0, discoveryGen = 0;

    /** Accumulated "print" state; P1/A1 printers send partial updates that must be merged. */
    private JSONObject printState = new JSONObject();

    private View settingsPanel, statusPanel;
    private EditText ipEdit, serialEdit, codeEdit;
    private TextView connText, stateText, fileText, percentText, layerText, timeText,
            nozzleText, bedText, chamberText, speedText, errorText, updatedText;
    private ProgressBar progress;
    private View cameraFrame;
    private ImageView cameraImage;
    private TextView cameraPlaceholder, cameraStatus, scanStatus;
    private Switch cameraSwitch;
    private Button scanButton;
    private LinearLayout scanResults;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("printer", MODE_PRIVATE);

        settingsPanel = findViewById(R.id.settingsPanel);
        statusPanel = findViewById(R.id.statusPanel);
        ipEdit = findViewById(R.id.ipEdit);
        serialEdit = findViewById(R.id.serialEdit);
        codeEdit = findViewById(R.id.codeEdit);
        connText = findViewById(R.id.connText);
        stateText = findViewById(R.id.stateText);
        fileText = findViewById(R.id.fileText);
        percentText = findViewById(R.id.percentText);
        layerText = findViewById(R.id.layerText);
        timeText = findViewById(R.id.timeText);
        nozzleText = findViewById(R.id.nozzleText);
        bedText = findViewById(R.id.bedText);
        chamberText = findViewById(R.id.chamberText);
        speedText = findViewById(R.id.speedText);
        errorText = findViewById(R.id.errorText);
        updatedText = findViewById(R.id.updatedText);
        progress = findViewById(R.id.progress);
        cameraFrame = findViewById(R.id.cameraFrame);
        cameraImage = findViewById(R.id.cameraImage);
        cameraPlaceholder = findViewById(R.id.cameraPlaceholder);
        cameraStatus = findViewById(R.id.cameraStatus);
        cameraSwitch = findViewById(R.id.cameraSwitch);
        scanButton = findViewById(R.id.scanButton);
        scanStatus = findViewById(R.id.scanStatus);
        scanResults = findViewById(R.id.scanResults);

        ipEdit.setText(prefs.getString("ip", ""));
        serialEdit.setText(prefs.getString("serial", ""));
        codeEdit.setText(prefs.getString("code", ""));

        ((Button) findViewById(R.id.saveButton)).setOnClickListener(v -> {
            prefs.edit()
                    .putString("ip", ipEdit.getText().toString().trim())
                    .putString("serial", serialEdit.getText().toString().trim().toUpperCase(Locale.ROOT))
                    .putString("code", codeEdit.getText().toString().trim())
                    .apply();
            showStatus();
            connect();
        });
        ((Button) findViewById(R.id.settingsButton)).setOnClickListener(v -> showSettings());
        ((Button) findViewById(R.id.refreshButton)).setOnClickListener(v -> {
            if (client == null) connect(); else client.requestFullStatus();
        });

        cameraSwitch.setChecked(prefs.getBoolean("camera", true));
        cameraFrame.setVisibility(cameraSwitch.isChecked() ? View.VISIBLE : View.GONE);
        cameraSwitch.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean("camera", on).apply();
            cameraFrame.setVisibility(on ? View.VISIBLE : View.GONE);
            if (on && client != null) startCamera(); else stopCamera();
        });

        scanButton.setOnClickListener(v -> startScan());
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (isConfigured()) {
            showStatus();
            connect();
            rediscover();
        } else {
            showSettings();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        disconnect();
        stopDiscovery();
        if (scanResults.getChildCount() == 0) scanStatus.setVisibility(View.GONE);
        scanButton.setEnabled(true);
    }

    private boolean isConfigured() {
        return !prefs.getString("ip", "").isEmpty()
                && !prefs.getString("serial", "").isEmpty()
                && !prefs.getString("code", "").isEmpty();
    }

    private void showSettings() {
        disconnect();
        stopDiscovery(); // a startup re-discovery shouldn't change the IP while the user edits it
        settingsPanel.setVisibility(View.VISIBLE);
        statusPanel.setVisibility(View.GONE);
    }

    private void showStatus() {
        settingsPanel.setVisibility(View.GONE);
        statusPanel.setVisibility(View.VISIBLE);
    }

    private void connect() {
        disconnect();
        if (!isConfigured()) return;
        printState = new JSONObject();
        render();
        client = new PrinterClient(prefs.getString("ip", ""), prefs.getString("serial", ""),
                prefs.getString("code", ""), this);
        client.start();
        if (cameraSwitch.isChecked()) startCamera();
    }

    private void disconnect() {
        if (client != null) {
            client.stop();
            client = null;
        }
        stopCamera();
    }

    // ---- camera ----

    private void startCamera() {
        stopCamera();
        if (!isConfigured()) return;
        cameraImage.setImageDrawable(null);
        cameraPlaceholder.setVisibility(View.VISIBLE);
        cameraPlaceholder.setText("Camera: connecting…");
        cameraStatus.setVisibility(View.GONE);
        final int gen = cameraGen;
        camera = new CameraClient(prefs.getString("ip", ""), prefs.getString("code", ""),
                new CameraClient.Listener() {
                    @Override
                    public void onCameraFrame(Bitmap frame) {
                        runOnUiThread(() -> {
                            if (gen != cameraGen) return;
                            cameraImage.setImageBitmap(frame);
                            cameraPlaceholder.setVisibility(View.GONE);
                        });
                    }

                    @Override
                    public void onCameraStatus(String text) {
                        runOnUiThread(() -> {
                            if (gen != cameraGen) return;
                            if (cameraPlaceholder.getVisibility() == View.VISIBLE) {
                                if (text != null) cameraPlaceholder.setText(text);
                            } else if (text == null) {
                                cameraStatus.setVisibility(View.GONE);
                            } else {
                                // keep the last frame, overlay the status
                                cameraStatus.setText(text);
                                cameraStatus.setVisibility(View.VISIBLE);
                            }
                        });
                    }
                });
        camera.start();
    }

    private void stopCamera() {
        cameraGen++;
        if (camera != null) {
            camera.stop();
            camera = null;
        }
    }

    // ---- discovery ----

    /** "Scan network" on the settings screen: list every printer that announces itself. */
    private void startScan() {
        scanResults.removeAllViews();
        scanStatus.setVisibility(View.VISIBLE);
        scanStatus.setText("Scanning for printers…");
        scanButton.setEnabled(false);
        startDiscovery(10_000, new PrinterDiscovery.Listener() {
            @Override
            public void onPrinterFound(PrinterDiscovery.Printer p) {
                addScanResult(p);
            }

            @Override
            public void onDiscoveryFinished(int count) {
                discovery = null;
                scanButton.setEnabled(true);
                scanStatus.setText(count == 0
                        ? "No printers found. Check that the phone is on the same Wi-Fi, or enter the details by hand."
                        : "Tap a printer to fill in its IP and serial, then enter its access code.");
            }
        });
    }

    private void addScanResult(PrinterDiscovery.Printer p) {
        // Replace an earlier row for the same printer (IP changed during the scan).
        for (int i = 0; i < scanResults.getChildCount(); i++) {
            if (p.serial.equals(scanResults.getChildAt(i).getTag())) {
                scanResults.removeViewAt(i);
                break;
            }
        }
        TextView row = new TextView(this);
        row.setTag(p.serial);
        String line2 = p.modelName() + " · " + p.ip;
        if ("cloud".equalsIgnoreCase(p.connect)) line2 += " · not in LAN-only mode";
        row.setText(p.name + "\n" + line2);
        row.setTextSize(16);
        int pad = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 10, getResources().getDisplayMetrics()));
        row.setPadding(pad, pad, pad, pad);
        TypedValue bg = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, bg, true);
        row.setBackgroundResource(bg.resourceId);
        row.setOnClickListener(v -> {
            ipEdit.setText(p.ip);
            serialEdit.setText(p.serial);
            if (!p.serial.equals(prefs.getString("serial", ""))) codeEdit.setText("");
            codeEdit.requestFocus();
            if (codeEdit.getText().length() == 0) {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(codeEdit, InputMethodManager.SHOW_IMPLICIT);
                Toast.makeText(this, "Now enter the access code from the printer's screen", Toast.LENGTH_LONG).show();
            }
        });
        scanResults.addView(row);
        scanStatus.setText("Scanning… " + scanResults.getChildCount() + " found");
    }

    /** On startup, look for the saved printer by serial in case DHCP gave it a new IP. */
    private void rediscover() {
        final String serial = prefs.getString("serial", "");
        if (serial.isEmpty()) return;
        startDiscovery(15_000, new PrinterDiscovery.Listener() {
            @Override
            public void onPrinterFound(PrinterDiscovery.Printer p) {
                if (!p.serial.equals(serial)) return;
                stopDiscovery();
                if (!serial.equals(prefs.getString("serial", ""))) return; // settings changed meanwhile
                if (p.ip.equals(prefs.getString("ip", ""))) return;
                prefs.edit().putString("ip", p.ip).apply();
                ipEdit.setText(p.ip);
                Toast.makeText(MainActivity.this, "Printer found at new address " + p.ip, Toast.LENGTH_SHORT).show();
                if (client != null) connect();
            }

            @Override
            public void onDiscoveryFinished(int count) {
                discovery = null;
            }
        });
    }

    /** Runs a discovery; {@code l} is called on the UI thread, and never after stopDiscovery(). */
    private void startDiscovery(long durationMs, PrinterDiscovery.Listener l) {
        stopDiscovery();
        final int gen = discoveryGen;
        discovery = new PrinterDiscovery(this, new PrinterDiscovery.Listener() {
            @Override
            public void onPrinterFound(PrinterDiscovery.Printer p) {
                runOnUiThread(() -> {
                    if (gen == discoveryGen) l.onPrinterFound(p);
                });
            }

            @Override
            public void onDiscoveryFinished(int count) {
                runOnUiThread(() -> {
                    if (gen == discoveryGen) l.onDiscoveryFinished(count);
                });
            }
        });
        discovery.start(durationMs);
    }

    private void stopDiscovery() {
        discoveryGen++;
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
    }

    // ---- PrinterClient.Listener (called on background threads) ----

    @Override
    public void onConnectionStatus(String text, boolean connected) {
        runOnUiThread(() -> {
            connText.setText(text);
            connText.setTextColor(connected ? Color.rgb(0x2E, 0x7D, 0x32) : Color.rgb(0xC6, 0x28, 0x28));
        });
    }

    @Override
    public void onReport(JSONObject message) {
        JSONObject print = message.optJSONObject("print");
        if (print == null) return;
        runOnUiThread(() -> {
            try {
                merge(printState, print);
            } catch (JSONException ignored) {
            }
            render();
            updatedText.setText("Updated " + DateFormat.getTimeInstance(DateFormat.MEDIUM).format(new Date()));
        });
    }

    private static void merge(JSONObject dst, JSONObject src) throws JSONException {
        Iterator<String> keys = src.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            Object v = src.get(k);
            Object existing = dst.opt(k);
            if (v instanceof JSONObject && existing instanceof JSONObject) {
                merge((JSONObject) existing, (JSONObject) v);
            } else {
                dst.put(k, v);
            }
        }
    }

    // ---- rendering ----

    private void render() {
        JSONObject p = printState;
        if (p.length() == 0) {
            stateText.setText("Waiting for printer…");
            fileText.setText("");
            percentText.setText("");
            layerText.setText("");
            timeText.setText("");
            nozzleText.setText("");
            bedText.setText("");
            chamberText.setVisibility(View.GONE);
            speedText.setText("");
            errorText.setVisibility(View.GONE);
            progress.setProgress(0);
            return;
        }

        String gcodeState = p.optString("gcode_state", "");
        stateText.setText(stateLabel(gcodeState));

        String file = p.optString("subtask_name", "");
        if (file.isEmpty()) file = p.optString("gcode_file", "");
        fileText.setText(file);

        int pct = p.optInt("mc_percent", 0);
        progress.setProgress(pct);
        percentText.setText(pct + "%");

        int layer = p.optInt("layer_num", 0);
        int total = p.optInt("total_layer_num", 0);
        layerText.setText(total > 0 ? "Layer " + layer + " / " + total : "");

        int remainingMin = p.optInt("mc_remaining_time", 0);
        boolean active = gcodeState.equals("RUNNING") || gcodeState.equals("PREPARE") || gcodeState.equals("PAUSE");
        if (active && remainingMin > 0) {
            Date eta = new Date(System.currentTimeMillis() + remainingMin * 60_000L);
            timeText.setText(formatDuration(remainingMin) + " left · done ≈ "
                    + DateFormat.getTimeInstance(DateFormat.SHORT).format(eta));
        } else {
            timeText.setText("");
        }

        nozzleText.setText("Nozzle  " + temp(p, "nozzle_temper", "nozzle_target_temper"));
        bedText.setText("Bed  " + temp(p, "bed_temper", "bed_target_temper"));
        if (p.has("chamber_temper") && p.optDouble("chamber_temper", 0) > 0) {
            chamberText.setVisibility(View.VISIBLE);
            chamberText.setText(String.format(Locale.ROOT, "Chamber  %.0f °C", p.optDouble("chamber_temper", 0)));
        } else {
            chamberText.setVisibility(View.GONE);
        }

        StringBuilder speed = new StringBuilder();
        speed.append("Speed  ").append(speedLabel(p.optInt("spd_lvl", 0)));
        String fan = p.optString("cooling_fan_speed", "");
        if (!fan.isEmpty()) {
            try {
                int f = Integer.parseInt(fan);
                speed.append("   ·   Part fan ").append(Math.round(f * 100 / 15.0 / 10.0) * 10).append("%");
            } catch (NumberFormatException ignored) {
            }
        }
        speedText.setText(speed.toString());

        StringBuilder err = new StringBuilder();
        long printError = p.optLong("print_error", 0);
        if (printError != 0) {
            err.append(String.format(Locale.ROOT, "Print error %08X", printError));
        }
        JSONArray hms = p.optJSONArray("hms");
        if (hms != null) {
            for (int i = 0; i < hms.length(); i++) {
                JSONObject h = hms.optJSONObject(i);
                if (h == null) continue;
                long attr = h.optLong("attr", 0);
                long code = h.optLong("code", 0);
                if (err.length() > 0) err.append('\n');
                err.append(String.format(Locale.ROOT, "HMS %04X_%04X_%04X_%04X",
                        (attr >> 16) & 0xFFFF, attr & 0xFFFF, (code >> 16) & 0xFFFF, code & 0xFFFF));
            }
        }
        if (err.length() > 0) {
            errorText.setVisibility(View.VISIBLE);
            errorText.setText(err.toString());
        } else {
            errorText.setVisibility(View.GONE);
        }
    }

    private static String temp(JSONObject p, String cur, String target) {
        double c = p.optDouble(cur, 0);
        double t = p.optDouble(target, 0);
        return t > 0
                ? String.format(Locale.ROOT, "%.0f / %.0f °C", c, t)
                : String.format(Locale.ROOT, "%.0f °C", c);
    }

    private static String stateLabel(String s) {
        switch (s) {
            case "IDLE": return "Idle";
            case "PREPARE": return "Preparing";
            case "RUNNING": return "Printing";
            case "PAUSE": return "Paused";
            case "FINISH": return "Finished";
            case "FAILED": return "Failed";
            case "SLICING": return "Slicing";
            case "": return "Unknown";
            default: return s;
        }
    }

    private static String speedLabel(int lvl) {
        switch (lvl) {
            case 1: return "Silent";
            case 2: return "Standard";
            case 3: return "Sport";
            case 4: return "Ludicrous";
            default: return "—";
        }
    }

    private static String formatDuration(int minutes) {
        int h = minutes / 60, m = minutes % 60;
        return h > 0 ? h + "h " + m + "m" : m + "m";
    }
}

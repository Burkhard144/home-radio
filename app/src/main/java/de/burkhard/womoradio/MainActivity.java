package de.burkhard.womoradio;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.hardware.ConsumerIrManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Home Radio – Fernbedienung fürs Radio.
 * Die Oberfläche liegt in assets/index.html. Hier werden der IR-Sender und
 * die WLAN-Schnittstelle des Radios (AirMusic / Magic-Plattform) angesteuert.
 */
public class MainActivity extends Activity {

    /** Feste Zugangsdaten der Radio-Firmware (gleich bei allen AirMusic-Radios). */
    private static final String RADIO_AUTH = Base64.encodeToString(
            "su3g4go6sk7:ji39454xu/^".getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);

    private WebView web;
    private ConsumerIrManager ir;
    private Vibrator vibrator;
    private final Object irLock = new Object();
    /** Jede neue Taste bekommt eine neue Nummer; ein laufendes "Gedrückthalten" endet, sobald sich die Nummer ändert. */
    private volatile int holdId = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        System.setProperty("http.keepAlive", "false"); // Das Radio mag keine offenen Verbindungen

        Window w = getWindow();
        w.setStatusBarColor(Color.parseColor("#2490EC"));
        w.setNavigationBarColor(Color.parseColor("#D6ECFF"));
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        try {
            ir = (ConsumerIrManager) getSystemService(Context.CONSUMER_IR_SERVICE);
        } catch (Exception e) {
            ir = null;
        }
        try {
            vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Exception e) {
            vibrator = null;
        }

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#E3F2FF"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "IR");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    @Override
    protected void onPause() {
        holdId++; // falls gerade eine Taste gehalten wird: aufhören zu senden
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    /* ===================== WLAN ===================== */

    /** Ergebnis einer HTTP-Anfrage: code 0 = keine Verbindung. */
    private static final class HttpResult {
        int code;
        String body = "";
    }

    private static HttpResult httpGet(String url, int timeoutMs) {
        return httpGet(url, timeoutMs, true);
    }

    /** radioAuth = true: mit den Zugangsdaten des Radios; false: normale Internet-Anfrage (z. B. Senderdatenbank). */
    private static HttpResult httpGet(String url, int timeoutMs, boolean radioAuth) {
        HttpResult r = new HttpResult();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            if (radioAuth) {
                c.setRequestProperty("Authorization", "Basic " + RADIO_AUTH);
                c.setRequestProperty("Connection", "close");
            } else {
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "HomeRadio/1.0 (Android)");
                c.setRequestProperty("Accept", "application/json");
            }
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 512 * 1024) out.write(buf, 0, n);
                in.close();
                r.body = out.toString("UTF-8");
            }
        } catch (Exception e) {
            if (r.code == 0) r.body = e.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
        return r;
    }

    private void callJs(final String script) {
        final WebView w = web;
        if (w == null) return;
        w.post(() -> w.evaluateJavascript(script, null));
    }

    /** Netze (erste drei Zahlen der IP), in denen das Handy gerade hängt – WLAN und Hotspot zuerst. */
    private static List<String[]> localNets() {
        List<String[]> preferred = new ArrayList<>();
        List<String[]> other = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy")
                        || name.startsWith("tun") || name.startsWith("ipsec") || name.startsWith("p2p")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    String prefix = ip.substring(0, ip.lastIndexOf('.') + 1);
                    String[] entry = new String[]{prefix, ip, name};
                    boolean wifi = name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")
                            || name.startsWith("softap") || name.startsWith("eth");
                    (wifi ? preferred : other).add(entry);
                }
            }
        } catch (Exception ignored) {
        }
        List<String[]> all = new ArrayList<>(preferred);
        if (all.isEmpty()) all.addAll(other);
        List<String[]> unique = new ArrayList<>();
        for (String[] e : all) {
            boolean dup = false;
            for (String[] u : unique) if (u[0].equals(e[0])) dup = true;
            if (!dup && unique.size() < 3) unique.add(e);
        }
        return unique;
    }

    /** Prüft, ob unter der Adresse ein AirMusic-Radio antwortet. Liefert dessen Namen oder null. */
    private static String probeRadio(String ip) {
        HttpResult r = httpGet("http://" + ip + "/irdevice.xml", 900);
        if (r.code == 0) return null;
        int a = r.body.indexOf("<friendlyName>");
        int b = r.body.indexOf("</friendlyName>");
        if (a >= 0 && b > a) {
            String n = r.body.substring(a + 14, b).trim();
            return n.isEmpty() ? "Internetradio" : n;
        }
        HttpResult s = httpGet("http://" + ip + "/background_play_status", 1500);
        if (s.code == 200 && (s.body.contains("<sid>") || s.body.contains("<vol>") || s.body.contains("INVALID_CMD"))) return "Internetradio";
        if (s.code == 0) return null;
        HttpResult i = httpGet("http://" + ip + "/init?language=de", 2500);
        if (i.code == 200 && (i.body.contains("<version>") || i.body.contains("<lang>") || i.body.contains("cur_play"))) {
            return "Internetradio";
        }
        return null;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web == null) {
            super.onBackPressed();
            return;
        }
        web.evaluateJavascript("(window.onBack && window.onBack()) ? 'ja' : 'nein'", value -> {
            if (value == null || !value.contains("ja")) {
                finish();
            }
        });
    }

    private static int[] parse(String csv) {
        if (csv == null || csv.trim().isEmpty()) return new int[0];
        String[] parts = csv.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Integer.parseInt(parts[i].trim());
        }
        return out;
    }

    private boolean transmit(int freq, int[] pattern) {
        if (ir == null || pattern.length == 0) return false;
        try {
            synchronized (irLock) {
                ir.transmit(freq, pattern);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Wird aus JavaScript als window.IR aufgerufen. */
    private class Bridge {

        @JavascriptInterface
        public boolean available() {
            try {
                return ir != null && ir.hasIrEmitter();
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String frequencies() {
            StringBuilder sb = new StringBuilder();
            try {
                if (ir != null) {
                    ConsumerIrManager.CarrierFrequencyRange[] r = ir.getCarrierFrequencies();
                    if (r != null) {
                        for (ConsumerIrManager.CarrierFrequencyRange f : r) {
                            if (sb.length() > 0) sb.append(';');
                            sb.append(f.getMinFrequency()).append('-').append(f.getMaxFrequency());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return sb.toString();
        }

        /** Einmal senden (z. B. für die Tastensuche). */
        @JavascriptInterface
        public boolean send(int freq, String patternCsv) {
            holdId++;
            return transmit(freq, parse(patternCsv));
        }

        /**
         * Wie an der echten Fernbedienung: erst das ganze Signal, dann alle 108 ms das
         * kurze Wiederholsignal, solange die Taste gedrückt bleibt (holdStop).
         */
        @JavascriptInterface
        public void holdStart(final int freq, String frameCsv, String repeatCsv, final int periodMs) {
            final int id = ++holdId;
            final int[] frame = parse(frameCsv);
            final int[] repeat = parse(repeatCsv);
            final int period = Math.max(40, periodMs);
            new Thread(() -> {
                long t0 = SystemClock.uptimeMillis();
                transmit(freq, frame);
                int k = 1;
                while (holdId == id && k < 600 && repeat.length > 0) {
                    long next = t0 + (long) period * k;
                    long now = SystemClock.uptimeMillis();
                    if (next > now) SystemClock.sleep(next - now);
                    if (holdId != id) break;
                    transmit(freq, repeat);
                    k++;
                }
            }, "ir-hold").start();
        }

        @JavascriptInterface
        public void holdStop() {
            holdId++;
        }

        /** HTTP-Anfrage ans Radio; die Antwort kommt über window.__httpDone(id, code, text) zurück. */
        @JavascriptInterface
        public void http(final int id, final String url, final int timeoutMs) {
            new Thread(() -> {
                HttpResult r = httpGet(url, Math.max(500, timeoutMs));
                callJs("window.__httpDone && window.__httpDone(" + id + "," + r.code + "," + JSONObject.quote(r.body) + ")");
            }, "radio-http").start();
        }

        /** Normale Internet-Anfrage (Senderdatenbank); Antwort über window.__httpDone(id, code, text). */
        @JavascriptInterface
        public void webGet(final int id, final String url, final int timeoutMs) {
            new Thread(() -> {
                HttpResult r = httpGet(url, Math.max(1000, timeoutMs), false);
                callJs("window.__httpDone && window.__httpDone(" + id + "," + r.code + "," + JSONObject.quote(r.body) + ")");
            }, "web-http").start();
        }

        /** Versionsnummer der App, z. B. 1.0.6 */
        @JavascriptInterface
        public String appVersion() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "";
            }
        }

        /** Sucht im eigenen WLAN nach AirMusic-Radios; Ergebnis über window.__scanDone(id, json). */
        @JavascriptInterface
        public void scan(final int id) {
            new Thread(() -> {
                JSONObject res = new JSONObject();
                JSONArray found = new JSONArray();
                JSONArray nets = new JSONArray();
                ExecutorService ex = Executors.newFixedThreadPool(48);
                try {
                    List<String[]> list = localNets();
                    List<String> ips = new ArrayList<>();
                    List<Future<String>> futures = new ArrayList<>();
                    for (String[] net : list) {
                        nets.put(net[1]);
                        for (int i = 1; i <= 254; i++) {
                            final String ip = net[0] + i;
                            if (ip.equals(net[1])) continue;
                            ips.add(ip);
                            futures.add(ex.submit(() -> probeRadio(ip)));
                        }
                    }
                    for (int i = 0; i < futures.size(); i++) {
                        String name = null;
                        try {
                            name = futures.get(i).get(15, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        }
                        if (name != null) {
                            JSONObject o = new JSONObject();
                            o.put("ip", ips.get(i));
                            o.put("name", name);
                            found.put(o);
                        }
                    }
                    res.put("found", found);
                    res.put("nets", nets);
                } catch (Exception e) {
                    try {
                        res.put("error", e.getClass().getSimpleName());
                    } catch (Exception ignored) {
                    }
                } finally {
                    ex.shutdownNow();
                }
                callJs("window.__scanDone && window.__scanDone(" + id + "," + JSONObject.quote(res.toString()) + ")");
            }, "radio-scan").start();
        }

        /** Eigene IP-Adressen des Handys (zur Anzeige). */
        @JavascriptInterface
        public String myIps() {
            StringBuilder sb = new StringBuilder();
            for (String[] n : localNets()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(n[1]);
            }
            return sb.toString();
        }

        /** Darf die App unverschlüsselt (http) mit dieser Adresse sprechen? */
        @JavascriptInterface
        public boolean cleartext(String host) {
            try {
                return android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host);
            } catch (Exception e) {
                return true;
            }
        }

        @JavascriptInterface
        public void buzz(int ms) {
            try {
                if (vibrator != null && vibrator.hasVibrator()) {
                    vibrator.vibrate(VibrationEffect.createOneShot(Math.max(5, ms), VibrationEffect.DEFAULT_AMPLITUDE));
                }
            } catch (Exception ignored) {
            }
        }
    }
}

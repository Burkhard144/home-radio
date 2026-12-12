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

/**
 * WoMo Radio – Infrarot-Fernbedienung fürs Radio.
 * Die Oberfläche liegt in assets/index.html, hier wird nur der IR-Sender angesteuert.
 */
public class MainActivity extends Activity {

    private WebView web;
    private ConsumerIrManager ir;
    private Vibrator vibrator;
    private final Object irLock = new Object();
    /** Jede neue Taste bekommt eine neue Nummer; ein laufendes "Gedrückthalten" endet, sobald sich die Nummer ändert. */
    private volatile int holdId = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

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
        super.onPause();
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

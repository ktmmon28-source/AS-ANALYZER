package com.asaudio.analyzer;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.*;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.util.Random;

public class MainActivity extends Activity {
    private static final int SR = 48000, BLOCK = 2048;
    private WebView web;
    private volatile boolean recording, generating;
    private Thread recThread, genThread;
    private volatile String genType = "pink";
    private volatile double genFreq = 1000, genAmp = 0.1;

    // Antrian sinyal generator, dipakai sebagai referensi internal
    private final short[] fifo = new short[SR * 2];
    private int head, tail, count;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopRec();
        stopGen();
        js("onStopped()");
    }

    private void js(final String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private synchronized void push(short[] d, int n) {
        for (int i = 0; i < n; i++) {
            fifo[head] = d[i];
            head = (head + 1) % fifo.length;
            if (count < fifo.length) count++; else tail = (tail + 1) % fifo.length;
        }
    }

    private synchronized void pop(short[] d, int n) {
        for (int i = 0; i < n; i++) {
            if (count > 0) {
                d[i] = fifo[tail];
                tail = (tail + 1) % fifo.length;
                count--;
            } else d[i] = 0;
        }
    }

    private synchronized void clearFifo() { head = tail = count = 0; }

    private static String b64(short[] s, int n) {
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            out[i * 2] = (byte) s[i];
            out[i * 2 + 1] = (byte) (s[i] >> 8);
        }
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private AudioRecord openRecord(int source, int mask) {
        try {
            int min = AudioRecord.getMinBufferSize(SR, mask, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return null;
            AudioRecord r = new AudioRecord(source, SR, mask, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min * 4, BLOCK * 16));
            if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
            r.release();
        } catch (Exception ignored) { }
        return null;
    }

    private void startRec() {
        if (recording) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1));
            js("onStopped('Izinkan mikrofon, lalu tekan START lagi')");
            return;
        }
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        int source = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED))
                ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
        AudioRecord r = openRecord(source, AudioFormat.CHANNEL_IN_STEREO);
        final int ch = r != null ? 2 : 1;
        if (r == null) r = openRecord(source, AudioFormat.CHANNEL_IN_MONO);
        if (r == null) { js("onStopped('Input audio gagal dibuka')"); return; }
        String name = "Mic HP";
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                r.setPreferredDevice(d);
                name = "USB: " + d.getProductName();
                break;
            }
            if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET) name = "Jack headset";
        }
        final AudioRecord rec = r;
        final String label = name.replaceAll("[^A-Za-z0-9 :._-]", "");
        recording = true;
        clearFifo();
        recThread = new Thread(() -> {
            short[] in = new short[BLOCK * ch];
            short[] a = new short[BLOCK], c = new short[BLOCK], ref = new short[BLOCK];
            try {
                rec.startRecording();
                js("onStarted(" + ch + ",'" + label + "')");
                while (recording) {
                    int got = rec.read(in, 0, in.length);
                    if (got <= 0) { js("onStopped('Input terputus')"); break; }
                    int n = got / ch;
                    for (int i = 0; i < n; i++) {
                        a[i] = in[i * ch];
                        c[i] = in[i * ch + ch - 1];
                    }
                    pop(ref, n);
                    js("onPcm('" + b64(a, n) + "','" + b64(c, n) + "','" + b64(ref, n) + "')");
                }
                rec.stop();
            } catch (Exception e) {
                js("onStopped('Gagal merekam')");
            } finally {
                recording = false;
                rec.release();
            }
        });
        recThread.start();
    }

    private void stopRec() {
        recording = false;
        join(recThread);
        recThread = null;
    }

    private void startGen() {
        if (generating) return;
        generating = true;
        clearFifo();
        genThread = new Thread(() -> {
            int min = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, SR, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, BLOCK * 4), AudioTrack.MODE_STREAM);
            Random rnd = new Random();
            double b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0, ph = 0, sw = 0, gain = 0;
            short[] out = new short[BLOCK];
            try {
                t.play();
                while (generating) {
                    String type = genType;
                    for (int i = 0; i < BLOCK; i++) {
                        double v, w = rnd.nextDouble() * 2 - 1;
                        if (type.equals("white")) v = w;
                        else if (type.equals("pink")) {
                            b0 = .99886 * b0 + w * .0555179; b1 = .99332 * b1 + w * .0750759;
                            b2 = .96900 * b2 + w * .1538520; b3 = .86650 * b3 + w * .3104856;
                            b4 = .55000 * b4 + w * .5329522; b5 = -.7616 * b5 - w * .0168980;
                            v = (b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * .5362) * .11;
                            b6 = w * .115926;
                        } else {
                            double f = genFreq;
                            if (type.equals("sweep")) {
                                f = 20 * Math.pow(1000, sw);
                                sw += 1.0 / (SR * 10);
                                if (sw >= 1) sw = 0;
                            }
                            ph += 2 * Math.PI * f / SR;
                            if (ph > 2 * Math.PI) ph -= 2 * Math.PI;
                            v = Math.sin(ph);
                        }
                        gain += (genAmp - gain) * 0.001;
                        out[i] = (short) Math.max(-32767, Math.min(32767, v * gain * 32767));
                    }
                    push(out, BLOCK);
                    if (t.write(out, 0, BLOCK) < 0) break;
                }
                t.stop();
            } catch (Exception ignored) {
            } finally {
                generating = false;
                t.release();
            }
        });
        genThread.start();
    }

    private void stopGen() {
        generating = false;
        join(genThread);
        genThread = null;
        clearFifo();
    }

    private static void join(Thread t) {
        if (t != null) try { t.join(800); } catch (InterruptedException ignored) { }
    }

    private class Bridge {
        @JavascriptInterface public void start() { runOnUiThread(() -> startRec()); }
        @JavascriptInterface public void stop() { runOnUiThread(() -> stopRec()); }
        @JavascriptInterface public void generator(boolean on, String type, double freq, double db) {
            genType = type;
            genFreq = Math.max(20, Math.min(20000, freq));
            genAmp = Math.pow(10, Math.min(0, db) / 20);
            runOnUiThread(() -> { if (on) startGen(); else stopGen(); });
        }
    }
}

package com.pink.cap;
import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.speech.*;
import android.webkit.*;
import android.widget.Toast;
import java.io.*;
import java.util.*;
import org.json.*;

public class MainActivity extends Activity {
  WebView w; ValueCallback<Uri[]> cb; Uri picked; boolean busy; String pendingLang;
  byte[] pcm; List<int[]> segs = new ArrayList<>(); JSONArray out = new JSONArray(); int idx, fails;
  Handler h = new Handler(Looper.getMainLooper()); SpeechRecognizer sr; Runnable timeout; String lang;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    w = new WebView(this);
    WebSettings s = w.getSettings();
    s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setMediaPlaybackRequiresUserGesture(false); s.setTextZoom(100);
    w.addJavascriptInterface(new Object() {
      @JavascriptInterface public void transcribe(final String l) {
        runOnUiThread(new Runnable() { public void run() { begin(l); } });
      }
      @JavascriptInterface public void save(String name, String text) {
        try {
          ContentValues v = new ContentValues();
          v.put(MediaStore.Downloads.DISPLAY_NAME, name);
          v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
          v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
          Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
          OutputStream o = getContentResolver().openOutputStream(u); o.write(text.getBytes("UTF-8")); o.close();
          toast("تم الحفظ في Downloads: " + name);
        } catch (Exception e) { toast("فشل الحفظ"); }
      }
    }, "Android");
    w.setWebViewClient(new WebViewClient() {
      @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
        Uri u = r.getUrl();
        if (!"appassets.local".equals(u.getHost())) return null;
        String p = u.getPath(); if (p == null || p.equals("/")) p = "/index.html";
        try {
          return new WebResourceResponse(p.endsWith(".html") ? "text/html" : "text/javascript", "UTF-8", getAssets().open("web" + p));
        } catch (Exception e) { return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", new HashMap<String, String>(), null); }
      }
    });
    w.setWebChromeClient(new WebChromeClient() {
      @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> c, FileChooserParams p) {
        if (cb != null) cb.onReceiveValue(null);
        cb = c;
        Intent i = new Intent(Intent.ACTION_GET_CONTENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("video/*");
        startActivityForResult(i, 1);
        return true;
      }
    });
    setContentView(w);
    w.loadUrl("https://appassets.local/index.html");
  }

  void js(final String code) { runOnUiThread(new Runnable() { public void run() { w.evaluateJavascript("window." + code, null); } }); }
  void toast(final String t) { runOnUiThread(new Runnable() { public void run() { Toast.makeText(MainActivity.this, t, Toast.LENGTH_LONG).show(); } }); }
  void fail(String m) { busy = false; js("onFail('" + m + "')"); }

  void begin(String l) {
    if (picked == null || busy) return;
    if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("onFail('مفيش خدمة تعرف على الكلام في الجهاز (محتاج تطبيق Google)')"); return; }
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      pendingLang = l; requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2); return;
    }
    busy = true; lang = l; out = new JSONArray(); segs.clear(); idx = 0; fails = 0;
    js("onProg('بفك صوت الفيديو...')");
    new Thread(new Runnable() { public void run() {
      try { decode(); } catch (Exception e) { fail("مقدرتش أفك الصوت: " + String.valueOf(e.getMessage()).replace("'", " ")); return; }
      cut();
      h.post(new Runnable() { public void run() { next(); } });
    } }).start();
  }

  @Override public void onRequestPermissionsResult(int rc, String[] p, int[] g) {
    if (rc == 2 && g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED && pendingLang != null) begin(pendingLang);
    else if (rc == 2) js("onFail('لازم تسمح بالميكروفون عشان محرك جوجل يشتغل')");
  }

  // video -> 16 kHz mono PCM16 in memory
  void decode() throws Exception {
    MediaExtractor ex = new MediaExtractor(); ex.setDataSource(this, picked, null);
    int ti = -1; MediaFormat f = null;
    for (int i = 0; i < ex.getTrackCount() && ti < 0; i++) { f = ex.getTrackFormat(i); if (f.getString(MediaFormat.KEY_MIME).startsWith("audio/")) ti = i; }
    if (ti < 0) throw new Exception("الفيديو مفيهوش صوت");
    ex.selectTrack(ti);
    MediaCodec c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
    c.configure(f, null, null, 0); c.start();
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
    int sr0 = f.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
    boolean inDone = false, outDone = false; double pos = 0;
    while (!outDone) {
      if (!inDone) {
        int ii = c.dequeueInputBuffer(10000);
        if (ii >= 0) {
          int n = ex.readSampleData(c.getInputBuffer(ii), 0);
          if (n < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
          else { c.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
        }
      }
      int oi = c.dequeueOutputBuffer(bi, 10000);
      if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        MediaFormat of = c.getOutputFormat(); sr0 = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      } else if (oi >= 0) {
        java.nio.ShortBuffer sb = c.getOutputBuffer(oi).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        int frames = sb.remaining() / ch; double step = sr0 / 16000.0;
        for (; pos < frames; pos += step) {
          int a = 0; for (int k = 0; k < ch; k++) a += sb.get((int) pos * ch + k);
          short v = (short) (a / ch); bo.write(v & 255); bo.write((v >> 8) & 255);
        }
        pos -= frames;
        c.releaseOutputBuffer(oi, false);
        if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
      }
    }
    c.stop(); c.release(); ex.release();
    pcm = bo.toByteArray();
  }

  double energy(int a, int b) { // mean abs of samples [a,b)
    long s = 0; int n = 0;
    for (int i = a; i < b && i * 2 + 1 < pcm.length; i++) { s += Math.abs((short) ((pcm[i * 2] & 255) | (pcm[i * 2 + 1] << 8))); n++; }
    return n == 0 ? 0 : (double) s / n;
  }

  // cut into ~3-6 s pieces at the quietest moment
  void cut() {
    int N = pcm.length / 2, st = 0;
    while (st < N) {
      int en = N;
      if (N - st > 6 * 16000 + 8000) {
        double best = 1e18; int bp = st + 5 * 16000;
        for (int p = st + 3 * 16000; p <= st + 6 * 16000; p += 1600) { double e = energy(p, p + 1600); if (e < best) { best = e; bp = p; } }
        en = bp;
      }
      if (energy(st, en) > 120) segs.add(new int[]{st, en});
      st = en;
    }
  }

  void next() {
    if (idx >= segs.size()) { busy = false; js("onDone(" + out.toString() + ")"); return; }
    js("onProg('بكتب الكلام... " + (idx * 100 / segs.size()) + "%')");
    final int[] sg = segs.get(idx);
    try {
      final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
      final int a = sg[0] * 2, bEnd = sg[1] * 2;
      new Thread(new Runnable() { public void run() {
        try { OutputStream o = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]); o.write(pcm, a, bEnd - a); o.close(); } catch (Exception e) { }
      } }).start();
      Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
      i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
      i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
      i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0]);
      i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
      i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
      i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000);
      if (sr != null) sr.destroy();
      sr = SpeechRecognizer.createSpeechRecognizer(this);
      sr.setRecognitionListener(new RecognitionListener() {
        public void onResults(Bundle r) {
          ArrayList<String> l = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
          done(l != null && !l.isEmpty() ? l.get(0) : "", 0);
        }
        public void onError(int e) { done("", e); }
        public void onReadyForSpeech(Bundle b) {} public void onBeginningOfSpeech() {} public void onRmsChanged(float v) {}
        public void onBufferReceived(byte[] b) {} public void onEndOfSpeech() {} public void onPartialResults(Bundle b) {} public void onEvent(int t, Bundle b) {}
      });
      timeout = new Runnable() { public void run() { done("", -1); } };
      h.postDelayed(timeout, 20000);
      sr.startListening(i);
    } catch (Exception e) { fail("خطأ: " + String.valueOf(e.getMessage()).replace("'", " ")); }
  }

  void done(String text, int err) {
    if (timeout == null) return;
    h.removeCallbacks(timeout); timeout = null;
    if (sr != null) { sr.cancel(); }
    try {
      if (!text.isEmpty()) { int[] sg = segs.get(idx); fails = 0;
        out.put(new JSONObject().put("s", sg[0] / 16000.0).put("e", sg[1] / 16000.0).put("t", text)); }
      else if (err != 0 && err != SpeechRecognizer.ERROR_NO_MATCH && err != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
        if (++fails >= 3 && out.length() == 0) { if (sr != null) sr.destroy(); fail("المحرك رفض ملفات الصوت (كود " + err + "). محتاج أندرويد 13+ وتطبيق Google محدّث ونت شغال"); return; }
      }
    } catch (JSONException e) { }
    idx++; next();
  }

  @Override protected void onActivityResult(int rc, int res, Intent d) {
    if (rc == 1 && cb != null) {
      picked = res == RESULT_OK && d != null ? d.getData() : null;
      cb.onReceiveValue(picked != null ? new Uri[]{picked} : null); cb = null;
    }
  }
}

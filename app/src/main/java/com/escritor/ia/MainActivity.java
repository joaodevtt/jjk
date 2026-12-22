package com.escritor.ia;

import android.app.Activity;
import android.content.*;
import android.os.Bundle;
import android.security.keystore.*;
import android.util.AtomicFile;
import android.util.Base64;
import android.webkit.*;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.security.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

public class MainActivity extends Activity {
  private WebView web;
  private volatile HttpURLConnection conn;
  private String exportText;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.setWebChromeClient(new WebChromeClient()); // habilita confirm/prompt
    web.addJavascriptInterface(new Bridge(), "App");
    setContentView(web);
    web.loadUrl("file:///android_asset/index.html");
  }

  private SecretKey key() throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
    if (ks.containsAlias("api")) return (SecretKey) ks.getKey("api", null);
    KeyGenerator g = KeyGenerator.getInstance("AES", "AndroidKeyStore");
    g.init(new KeyGenParameterSpec.Builder("api", 3).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
    return g.generateKey();
  }

  private String apiKey() throws Exception {
    String s = getPreferences(0).getString("k", null);
    if (s == null) return "";
    String[] p = s.split(":");
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(2, key(), new GCMParameterSpec(128, Base64.decode(p[0], 2)));
    return new String(c.doFinal(Base64.decode(p[1], 2)), "UTF-8");
  }

  private static String read(InputStream in) throws IOException {
    if (in == null) return "";
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] buf = new byte[8192]; int n;
    while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
    in.close();
    return o.toString("UTF-8");
  }

  class Bridge {
    private AtomicFile file() { return new AtomicFile(new File(getFilesDir(), "livros.json")); }

    @JavascriptInterface public String load() {
      try { return new String(file().readFully(), "UTF-8"); } catch (Exception e) { return ""; }
    }
    @JavascriptInterface public void save(String s) {
      FileOutputStream o = null;
      try { o = file().startWrite(); o.write(s.getBytes("UTF-8")); file().finishWrite(o); }
      catch (Exception e) { if (o != null) file().failWrite(o); }
    }
    @JavascriptInterface public boolean setKey(String k) {
      try {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(1, key());
        String v = Base64.encodeToString(c.getIV(), 2) + ":" + Base64.encodeToString(c.doFinal(k.getBytes("UTF-8")), 2);
        getPreferences(0).edit().putString("k", v).apply(); return true;
      } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean hasKey() { return getPreferences(0).contains("k"); }

    @JavascriptInterface public void request(final int id, final String url, final String body) {
      new Thread(() -> {
        int code = 0; String res = "";
        try {
          if (!url.startsWith("https://")) throw new IOException("A URL precisa começar com https://");
          HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
          conn = c;
          c.setInstanceFollowRedirects(false);
          c.setConnectTimeout(20000); c.setReadTimeout(300000);
          // a chave da NVIDIA nunca vai para o site de pesquisa
          if (url.startsWith("https://api.tavily.com/")) c.setRequestProperty("X-Tavily-Access-Mode", "keyless");
          else c.setRequestProperty("Authorization", "Bearer " + apiKey());
          if (!body.isEmpty()) {
            c.setDoOutput(true); c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes("UTF-8")); }
          }
          code = c.getResponseCode();
          res = read(code < 400 ? c.getInputStream() : c.getErrorStream());
        } catch (UnknownHostException | ConnectException e) { code = -1; }
        catch (SocketTimeoutException e) { code = -2; }
        catch (Exception e) { res = String.valueOf(e.getMessage()); }
        final String js = "done(" + id + "," + code + "," + JSONObject.quote(res) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
      }).start();
    }
    @JavascriptInterface public void cancel() {
      final HttpURLConnection c = conn;
      if (c != null) new Thread(c::disconnect).start();
    }
    @JavascriptInterface public void saveFile(String name, String text) {
      String file = name.replaceAll("[\\\\/:*?\"<>|]", "_") + ".txt";
      String msg = "Salvo em Downloads/EscritorIA/" + file;
      try {
        OutputStream o;
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          String old = getPreferences(0).getString("f:" + file, null);
          android.net.Uri uri = old == null ? null : android.net.Uri.parse(old);
          try { o = getContentResolver().openOutputStream(uri, "wt"); }
          catch (Exception e) {
            ContentValues v = new ContentValues();
            v.put("_display_name", file);
            v.put("mime_type", "text/plain");
            v.put("relative_path", "Download/EscritorIA");
            uri = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            o = getContentResolver().openOutputStream(uri, "wt");
            getPreferences(0).edit().putString("f:" + file, uri.toString()).apply();
          }
        } else {
          File f = new File(getExternalFilesDir(null), file);
          o = new FileOutputStream(f);
          msg = "Salvo em " + f.getPath();
        }
        try (OutputStream out = o) { out.write(text.getBytes("UTF-8")); }
      } catch (Exception e) { msg = "Não consegui salvar o arquivo"; }
      final String m = msg;
      runOnUiThread(() -> Toast.makeText(MainActivity.this, m, Toast.LENGTH_LONG).show());
    }
    @JavascriptInterface public void export(String name, String text) {
      exportText = text;
      startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
          .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), 1);
    }
  }

  @Override protected void onActivityResult(int req, int result, Intent data) {
    if (req != 1 || result != RESULT_OK || data == null) return;
    try (OutputStream o = getContentResolver().openOutputStream(data.getData())) {
      o.write(exportText.getBytes("UTF-8"));
      Toast.makeText(this, "Livro exportado", Toast.LENGTH_SHORT).show();
    } catch (Exception e) { Toast.makeText(this, "Falha ao exportar", Toast.LENGTH_LONG).show(); }
  }
}

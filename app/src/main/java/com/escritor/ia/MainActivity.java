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
  private boolean exportPdf;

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
          c.setRequestProperty("Authorization", "Bearer " + apiKey());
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
    @JavascriptInterface public void importBook() {
      startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
          .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 2);
    }
    @JavascriptInterface public void export(String name, String text) {
      exportText = text;
      exportPdf = name.endsWith(".pdf");
      startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
          .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), 1);
    }
  }

  // página A4 (595x842) com margem de 50
  private void writePdf(String text, OutputStream o) throws IOException {
    android.text.TextPaint paint = new android.text.TextPaint(1);
    paint.setTextSize(12);
    paint.setTypeface(android.graphics.Typeface.SERIF);
    android.text.StaticLayout l = android.text.StaticLayout.Builder
        .obtain(text, 0, text.length(), paint, 495).setLineSpacing(4, 1).build();
    android.graphics.pdf.PdfDocument doc = new android.graphics.pdf.PdfDocument();
    int line = 0, n = 1;
    while (line < l.getLineCount()) {
      int top = l.getLineTop(line), end = line + 1;
      while (end < l.getLineCount() && l.getLineBottom(end) - top <= 742) end++;
      android.graphics.pdf.PdfDocument.Page page = doc.startPage(
          new android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, n++).create());
      android.graphics.Canvas c = page.getCanvas();
      c.translate(50, 50 - top);
      c.clipRect(0, top, 495, l.getLineBottom(end - 1));
      l.draw(c);
      doc.finishPage(page);
      line = end;
    }
    doc.writeTo(o);
    doc.close();
  }

  private void importFile(android.net.Uri uri) {
    try {
      String name = "Livro importado";
      try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
        if (c != null && c.moveToFirst())
          name = c.getString(c.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME));
      }
      if (name.toLowerCase().endsWith(".pdf")) { importPdf(uri, name.substring(0, name.length() - 4)); return; }
      if (!name.toLowerCase().matches(".*\\.(txt|md)")) {
        Toast.makeText(this, "Escolha um arquivo .txt ou .md", Toast.LENGTH_LONG).show();
        return;
      }
      String text = read(getContentResolver().openInputStream(uri));
      // arquivo antigo do Windows (ANSI)
      if (text.indexOf('\uFFFD') >= 0) {
        try (InputStream in = getContentResolver().openInputStream(uri);
             Reader r = new InputStreamReader(in, "windows-1252")) {
          StringBuilder b = new StringBuilder();
          char[] buf = new char[8192]; int n;
          while ((n = r.read(buf)) > 0) b.append(buf, 0, n);
          text = b.toString();
        }
      }
      web.evaluateJavascript("imported(" + JSONObject.quote(name) + "," + JSONObject.quote(text) + ")", null);
    } catch (Exception e) { Toast.makeText(this, "Falha ao importar", Toast.LENGTH_LONG).show(); }
  }

  private void importPdf(final android.net.Uri uri, final String name) {
    Toast.makeText(this, "Lendo o PDF, aguarde...", Toast.LENGTH_LONG).show();
    new Thread(() -> {
      String text = "";
      try (InputStream in = getContentResolver().openInputStream(uri)) {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(getApplicationContext());
        try (com.tom_roush.pdfbox.pdmodel.PDDocument doc = com.tom_roush.pdfbox.pdmodel.PDDocument.load(in)) {
          text = new com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc);
        }
      } catch (Throwable e) {
        runOnUiThread(() -> Toast.makeText(this, "Falha ao ler o PDF (protegido ou grande demais?)", Toast.LENGTH_LONG).show());
        return;
      }
      // junta as linhas quebradas pela página em parágrafos
      StringBuilder b = new StringBuilder();
      for (String raw : text.split("\n")) {
        String l = raw.trim();
        if (l.isEmpty() || l.matches("\\d+")) continue;
        boolean title = l.matches("(?iu)cap[íi]tulo\\s+(\\d+|[ivxlc]+)\\b.{0,60}");
        if (title) b.append("\n\n").append(l).append("\n\n");
        else b.append(l).append(l.matches(".*[.!?:…\"”]") ? "\n\n" : " ");
      }
      final String result = b.toString().replaceAll("\n{3,}", "\n\n").trim();
      runOnUiThread(() -> {
        if (result.isEmpty()) Toast.makeText(this, "Esse PDF não tem texto (é só imagem)", Toast.LENGTH_LONG).show();
        else web.evaluateJavascript("imported(" + JSONObject.quote(name) + "," + JSONObject.quote(result) + ")", null);
      });
    }).start();
  }

  @Override protected void onActivityResult(int req, int result, Intent data) {
    if (req == 2) {
      if (result == RESULT_OK && data != null) importFile(data.getData());
      return;
    }
    if (req != 1 || result != RESULT_OK || data == null) return;
    try (OutputStream o = getContentResolver().openOutputStream(data.getData())) {
      if (exportPdf) writePdf(exportText, o); else o.write(exportText.getBytes("UTF-8"));
      Toast.makeText(this, "Livro exportado", Toast.LENGTH_SHORT).show();
    } catch (Exception e) { Toast.makeText(this, "Falha ao exportar", Toast.LENGTH_LONG).show(); }
  }
}

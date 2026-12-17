package org.taku.go2lab;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;

/** A new key for each Termux process. Never publish it to WebView, URLs or argv. */
final class Session {
  private static volatile Session active;
  private final String secret;
  private final SSLSocketFactory factory;

  private Session(String value) throws Exception {
    if (!value.matches("[0-9a-f]{64}")) throw new IOException("PHONE_SESSION_REQUIRED");
    secret = value;
    byte[] key = new byte[32];
    for (int i=0;i<32;i++) key[i]=(byte)Integer.parseInt(value.substring(i*2,i*2+2),16);
    X509TrustManager pin = new X509TrustManager() {
      public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
      public void checkClientTrusted(X509Certificate[] c, String auth) throws CertificateException {
        throw new CertificateException("Not a server");
      }
      public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
        if (chain == null || chain.length != 1) throw new CertificateException("Invalid chain");
        X509Certificate cert = chain[0];
        try {
          cert.checkValidity();
          cert.verify(cert.getPublicKey());
          Mac mac = Mac.getInstance("HmacSHA256");
          mac.init(new SecretKeySpec(key, "HmacSHA256"));
          X500Principal expected = new X500Principal("CN=" + hex(mac.doFinal(cert.getPublicKey().getEncoded())));
          if (!expected.equals(cert.getSubjectX500Principal())) throw new CertificateException("Wrong session");
        } catch (GeneralSecurityException e) { throw new CertificateException(e); }
      }
    };
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(null, new TrustManager[]{pin}, null);
    factory = tls.getSocketFactory();
  }

  private static String hex(byte[] bytes) {
    StringBuilder result = new StringBuilder();
    for (byte b:bytes) result.append(Integer.toHexString(256+(b & 255)).substring(1));
    return result.toString();
  }
  static void restore(Context context) {
    String saved = context.getSharedPreferences("runtime", 0).getString("session", "");
    if (!saved.isEmpty()) try { use(saved); } catch (Exception invalid) { active=null; }
  }
  static synchronized String rotate(Context context) throws Exception {
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    String value = hex(key);
    if (!context.getSharedPreferences("runtime", 0).edit().putString("session",value).commit())
      throw new IOException("SESSION_SAVE_FAILED");
    use(value);
    return value;
  }
  static void use(String value) throws Exception { active = new Session(value); }

  static HttpsURLConnection open(int port, String path) throws IOException {
    Session current = active;
    if (current == null) throw new IOException("PHONE_SESSION_REQUIRED");
    if ((port!=18845 && port!=18846) || !path.startsWith("/") || path.contains("\\")
        || path.contains("\r") || path.contains("\n")) throw new IOException("INVALID_ROUTE");
    URL target = new URL("https://127.0.0.1:" + port + path);
    HttpsURLConnection c = (HttpsURLConnection)target.openConnection(Proxy.NO_PROXY);
    c.setSSLSocketFactory(current.factory);
    c.setInstanceFollowRedirects(false);
    c.setUseCaches(false);
    // Python serves one request per TLS connection, including error replies.
    c.setRequestProperty("Connection", "close");
    c.setRequestProperty("Authorization", "Bearer " + current.secret);
    return c;
  }
}

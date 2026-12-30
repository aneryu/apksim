package dev.apksim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.KeyStoreSpi;
import java.security.Provider;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only {@code AndroidCAStore} JCA {@link KeyStore} backed by the JVM's trusted root certificates (and any
 * {@code --network-trust} CAs) under Android's {@code system:<hash>.<index>} alias scheme.
 *
 * <p>Android's Conscrypt exposes system CAs through {@code KeyStore.getInstance("AndroidCAStore")} with aliases
 * matching the OpenSSL subject-hash filenames in {@code /system/etc/security/cacerts}. Chromium/WebView's
 * {@code X509Util} checks both that directory and {@code AndroidCAStore.getCertificate("system:" + hash + "." + i)}
 * to decide whether a validated chain terminates at a known system root (returning {@code ERR_CERT_AUTHORITY_INVALID}
 * when {@code AndroidCAStore} is absent), and libraries such as OkHttp query {@code AndroidCAStore} directly.
 *
 * <p>Provider registration is synchronous and cheap (&lt;0.1 ms, no disk I/O); certificates are loaded lazily when a
 * caller actually invokes {@code load(...)}.
 */
public final class SimCaStore {
  static final String NAME = "AndroidCAStore";
  private static volatile boolean installed;

  private SimCaStore() {}

  static void install() {
    if (installed) return;
    synchronized (SimCaStore.class) {
      if (installed) return;
      if (Security.getProvider(NAME) == null) Security.addProvider(new CaProvider());
      installed = true;
    }
  }

  private static final class CaProvider extends Provider {
    CaProvider() {
      super(NAME, "1.0", "apksim AndroidCAStore");
      put("KeyStore.AndroidCAStore", Store.class.getName());
    }
  }

  /** {@code KeyStore.getInstance("AndroidCAStore")}: read-only system CA entries under {@code system:<hash>.<n>}. */
  public static final class Store extends KeyStoreSpi {
    private volatile Map<String, X509Certificate> certs = Collections.emptyMap();

    @Override
    public Key engineGetKey(String alias, char[] password) {
      return null;
    }

    @Override
    public Certificate[] engineGetCertificateChain(String alias) {
      return null;
    }

    @Override
    public Certificate engineGetCertificate(String alias) {
      return alias == null ? null : certs.get(alias);
    }

    @Override
    public Date engineGetCreationDate(String alias) {
      X509Certificate cert = alias == null ? null : certs.get(alias);
      return cert == null ? null : cert.getNotBefore();
    }

    @Override
    public void engineSetKeyEntry(String alias, Key key, char[] password, Certificate[] chain) {
      throw new UnsupportedOperationException("AndroidCAStore is read-only");
    }

    @Override
    public void engineSetKeyEntry(String alias, byte[] key, Certificate[] chain) {
      throw new UnsupportedOperationException("AndroidCAStore is read-only");
    }

    @Override
    public void engineSetCertificateEntry(String alias, Certificate cert) {
      throw new UnsupportedOperationException("AndroidCAStore is read-only");
    }

    @Override
    public void engineDeleteEntry(String alias) {
      throw new UnsupportedOperationException("AndroidCAStore is read-only");
    }

    @Override
    public Enumeration<String> engineAliases() {
      return Collections.enumeration(certs.keySet());
    }

    @Override
    public boolean engineContainsAlias(String alias) {
      return alias != null && certs.containsKey(alias);
    }

    @Override
    public int engineSize() {
      return certs.size();
    }

    @Override
    public boolean engineIsKeyEntry(String alias) {
      return false;
    }

    @Override
    public boolean engineIsCertificateEntry(String alias) {
      return engineContainsAlias(alias);
    }

    @Override
    public String engineGetCertificateAlias(Certificate cert) {
      if (!(cert instanceof X509Certificate)) return null;
      for (Map.Entry<String, X509Certificate> e : certs.entrySet()) {
        if (e.getValue().equals(cert)) return e.getKey();
      }
      return null;
    }

    @Override
    public void engineStore(OutputStream stream, char[] password) {
      throw new UnsupportedOperationException("AndroidCAStore is read-only");
    }

    @Override
    public void engineLoad(InputStream stream, char[] password) throws IOException {
      if (stream != null) throw new UnsupportedOperationException("AndroidCAStore takes no InputStream");
      if (password != null) throw new UnsupportedOperationException("AndroidCAStore takes no password");
      loadSystemRoots();
    }

    @Override
    public void engineLoad(KeyStore.LoadStoreParameter param) throws IOException {
      if (param != null) throw new UnsupportedOperationException("AndroidCAStore takes no LoadStoreParameter");
      loadSystemRoots();
    }

    private void loadSystemRoots() throws IOException {
      try {
        Map<String, X509Certificate> byName = DevicePaths.systemCacerts();
        Map<String, X509Certificate> map = new LinkedHashMap<>(byName.size() * 2);
        for (Map.Entry<String, X509Certificate> e : byName.entrySet()) {
          map.put("system:" + e.getKey(), e.getValue());
        }
        certs = Collections.unmodifiableMap(map);
      } catch (IOException e) {
        throw e;
      } catch (Exception e) {
        throw new IOException("Failed to load AndroidCAStore", e);
      }
    }
  }
}

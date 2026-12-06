package com.muyu.sunshine.daemon;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.*;

/**
 * Zero-dependency RSA-2048 X.509v3 Certificate generator, TLS SSLContext builder,
 * and Paired Moonlight Client registry stored under /data/adb/muyu_sunshine/.
 */
public final class CertStore {
    public static final class PairedClient {
        public final String uniqueId;
        public final String name;
        public final String certPem;
        public final String sha256;

        public PairedClient(String uniqueId, String name, String certPem, String sha256) {
            this.uniqueId = uniqueId;
            this.name = name;
            this.certPem = certPem;
            this.sha256 = sha256;
        }
    }

    private final File mDir;
    private String mUniqueId;
    private PrivateKey mServerKey;
    private X509Certificate mServerCert;
    private byte[] mServerCertPemBytes;
    private SSLContext mSslContext;
    private final Map<String, PairedClient> mClientsBySha256 = new ConcurrentHashMap<>();
    private final Map<String, PairedClient> mClientsByUid = new ConcurrentHashMap<>();

    public CertStore(File dir) {
        mDir = dir;
        if (!mDir.exists()) mDir.mkdirs();
    }

    public synchronized void init() throws Exception {
        File uidFile = new File(mDir, "uniqueid.txt");
        if (uidFile.exists()) {
            mUniqueId = new String(readAll(uidFile), StandardCharsets.UTF_8).trim();
        }
        if (mUniqueId == null || mUniqueId.length() < 8) {
            mUniqueId = UUID.randomUUID().toString().toUpperCase(Locale.US);
            writeAll(uidFile, mUniqueId.getBytes(StandardCharsets.UTF_8));
        }

        File keyFile = new File(mDir, "server.key.der");
        File certFile = new File(mDir, "server.crt");
        if (keyFile.exists() && certFile.exists()) {
            try {
                byte[] keyDer = readAll(keyFile);
                KeyFactory kf = KeyFactory.getInstance("RSA");
                mServerKey = kf.generatePrivate(new PKCS8EncodedKeySpec(keyDer));
                mServerCertPemBytes = readAll(certFile);
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                mServerCert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(mServerCertPemBytes));
            } catch (Throwable t) {
                mServerKey = null;
                mServerCert = null;
            }
        }

        if (mServerKey == null || mServerCert == null) {
            generateSelfSignedCert();
            writeAll(keyFile, mServerKey.getEncoded());
            writeAll(certFile, mServerCertPemBytes);
        }

        loadPairedClients();
        buildSslContext();
    }

    public String getUniqueId() { return mUniqueId; }
    public PrivateKey getServerKey() { return mServerKey; }
    public X509Certificate getServerCert() { return mServerCert; }
    public byte[] getServerCertPemBytes() { return mServerCertPemBytes; }
    public SSLContext getSslContext() { return mSslContext; }

    public byte[] signSha256Rsa(byte[] data) throws Exception {
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(mServerKey);
        sig.update(data);
        return sig.sign();
    }

    public static boolean verifySha256Rsa(X509Certificate cert, byte[] data, byte[] signature) {
        try {
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(cert.getPublicKey());
            sig.update(data);
            return sig.verify(signature);
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized void addPairedClient(String uniqueId, String name, X509Certificate cert, String pem) {
        try {
            String sha = sha256Hex(cert.getEncoded());
            PairedClient pc = new PairedClient(
                    uniqueId != null ? uniqueId : sha.substring(0, 16),
                    (name != null && !name.isEmpty()) ? name : "Moonlight Client",
                    pem, sha);
            mClientsBySha256.put(sha, pc);
            mClientsByUid.put(pc.uniqueId, pc);
            savePairedClients();
        } catch (Throwable ignored) {}
    }

    public synchronized void removePairedClientByUid(String uid) {
        if (uid == null) return;
        PairedClient pc = mClientsByUid.remove(uid);
        if (pc != null) mClientsBySha256.remove(pc.sha256);
        savePairedClients();
    }

    public synchronized void clearAllPairedClients() {
        mClientsBySha256.clear();
        mClientsByUid.clear();
        savePairedClients();
    }

    public boolean isClientCertPaired(X509Certificate cert) {
        if (cert == null) return false;
        try {
            return mClientsBySha256.containsKey(sha256Hex(cert.getEncoded()));
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isUidPaired(String uid) {
        return uid != null && mClientsByUid.containsKey(uid);
    }

    public List<PairedClient> getPairedClients() {
        return new ArrayList<>(mClientsBySha256.values());
    }

    private void loadPairedClients() {
        mClientsBySha256.clear();
        mClientsByUid.clear();
        File f = new File(mDir, "paired_clients.json");
        if (!f.exists()) return;
        try {
            JSONArray arr = new JSONArray(new String(readAll(f), StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                PairedClient pc = new PairedClient(
                        o.optString("uid", ""),
                        o.optString("name", "Moonlight"),
                        o.optString("pem", ""),
                        o.optString("sha256", ""));
                if (!pc.sha256.isEmpty()) {
                    mClientsBySha256.put(pc.sha256, pc);
                    if (!pc.uniqueId.isEmpty()) mClientsByUid.put(pc.uniqueId, pc);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void savePairedClients() {
        try {
            JSONArray arr = new JSONArray();
            for (PairedClient pc : mClientsBySha256.values()) {
                JSONObject o = new JSONObject();
                o.put("uid", pc.uniqueId);
                o.put("name", pc.name);
                o.put("pem", pc.certPem);
                o.put("sha256", pc.sha256);
                arr.put(o);
            }
            writeAll(new File(mDir, "paired_clients.json"), arr.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private void buildSslContext() throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("sunshine", mServerKey, "sunshine".toCharArray(), new java.security.cert.Certificate[]{mServerCert});

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "sunshine".toCharArray());

        // Accept any client cert at TLS layer; HTTPS handler checks isClientCertPaired() explicitly!
        TrustManager[] tms = new TrustManager[]{
            new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }
        };

        mSslContext = SSLContext.getInstance("TLS");
        mSslContext.init(kmf.getKeyManagers(), tms, new SecureRandom());
    }

    // ==================== Minimal Pure-Java DER X.509v3 Self-Signed RSA-2048 Cert ====================

    private void generateSelfSignedCert() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        mServerKey = kp.getPrivate();

        byte[] serial = derInt(new BigInteger(63, new SecureRandom()).abs().add(BigInteger.ONE));
        // sha256WithRSAEncryption OID: 1.2.840.113549.1.1.11
        byte[] sigAlg = derSeq(concat(derOid(new byte[]{0x2a,(byte)0x86,0x48,(byte)0x86,(byte)0xf7,0x0d,0x01,0x01,0x0b}), new byte[]{0x05, 0x00}));
        // CN=NVIDIA GameStream Server
        byte[] cnOid = derOid(new byte[]{0x55, 0x04, 0x03});
        byte[] cnVal = derUtf8("NVIDIA GameStream Server");
        byte[] name = derSeq(derSet(derSeq(concat(cnOid, cnVal))));

        SimpleDateFormat sdf = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.add(Calendar.DAY_OF_YEAR, -1);
        byte[] notBefore = derUtcTime(sdf.format(cal.getTime()));
        cal.add(Calendar.YEAR, 20);
        byte[] notAfter = derUtcTime(sdf.format(cal.getTime()));
        byte[] validity = derSeq(concat(notBefore, notAfter));

        byte[] spki = kp.getPublic().getEncoded();
        byte[] version = derExplicit(0, derInt(BigInteger.valueOf(2))); // v3

        byte[] tbs = derSeq(concat(version, serial, sigAlg, name, validity, name, spki));

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(mServerKey);
        sig.update(tbs);
        byte[] sigBytes = sig.sign();

        byte[] certDer = derSeq(concat(tbs, sigAlg, derBitString(sigBytes)));

        String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certDer);
        String pem = "-----BEGIN CERTIFICATE-----\n" + b64 + "\n-----END CERTIFICATE-----\n";
        mServerCertPemBytes = pem.getBytes(StandardCharsets.US_ASCII);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        mServerCert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int len = content.length;
        if (len < 128) {
            o.write(len);
        } else if (len < 256) {
            o.write(0x81); o.write(len);
        } else {
            o.write(0x82); o.write((len >> 8) & 0xFF); o.write(len & 0xFF);
        }
        o.write(content, 0, content.length);
        return o.toByteArray();
    }

    private static byte[] derSeq(byte[] c) { return derTag(0x30, c); }
    private static byte[] derSet(byte[] c) { return derTag(0x31, c); }
    private static byte[] derExplicit(int n, byte[] c) { return derTag(0xA0 | n, c); }
    private static byte[] derInt(BigInteger v) { return derTag(0x02, v.toByteArray()); }
    private static byte[] derOid(byte[] oid) { return derTag(0x06, oid); }
    private static byte[] derUtf8(String s) { return derTag(0x0C, s.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] derUtcTime(String s) { return derTag(0x17, s.getBytes(StandardCharsets.US_ASCII)); }
    private static byte[] derBitString(byte[] b) {
        byte[] out = new byte[b.length + 1];
        out[0] = 0;
        System.arraycopy(b, 0, out, 1, b.length);
        return derTag(0x03, out);
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    public static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            return out.toByteArray();
        }
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }
}

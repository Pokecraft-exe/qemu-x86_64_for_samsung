import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;

import java.io.File;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Collections;

/**
 * Tiny APK signer/verifier on top of Google's apksig library, used by
 * build-apk-termux.sh so that no Android-runtime based tool (dalvikvm) is
 * needed. apksig also 4-byte-aligns uncompressed entries, so zipalign is
 * not required.
 *
 *   java -cp apksig.jar:. ApkSign sign KEYSTORE PASSWORD ALIAS MIN_SDK IN.apk OUT.apk
 *   java -cp apksig.jar:. ApkSign verify APK
 */
public final class ApkSign {
    public static void main(String[] a) throws Exception {
        if (a.length == 2 && a[0].equals("verify")) {
            ApkVerifier.Result r = new ApkVerifier.Builder(new File(a[1])).build().verify();
            for (ApkVerifier.IssueWithParams e : r.getErrors()) {
                System.err.println("error: " + e);
            }
            System.out.println("verified=" + r.isVerified()
                    + " v2=" + r.isVerifiedUsingV2Scheme()
                    + " v3=" + r.isVerifiedUsingV3Scheme());
            System.exit(r.isVerified() ? 0 : 1);
        }
        if (a.length != 7 || !a[0].equals("sign")) {
            System.err.println("usage: ApkSign sign KEYSTORE PASSWORD ALIAS MIN_SDK IN OUT"
                    + " | ApkSign verify APK");
            System.exit(2);
        }
        char[] pass = a[2].toCharArray();
        KeyStore ks = KeyStore.getInstance(new File(a[1]), pass);
        PrivateKey key = (PrivateKey) ks.getKey(a[3], pass);
        X509Certificate cert = (X509Certificate) ks.getCertificate(a[3]);
        if (key == null || cert == null) {
            throw new IllegalArgumentException("alias " + a[3] + " not found in " + a[1]);
        }
        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
                "CERT", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(new File(a[5]))
                .setOutputApk(new File(a[6]))
                .setMinSdkVersion(Integer.parseInt(a[4]))
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setCreatedBy("build-apk-termux.sh")
                .build()
                .sign();
    }
}

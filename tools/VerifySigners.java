// Run via check_release.py using JDK 17+ and the Android SDK's apksigner.jar.
import com.android.apksig.ApkVerifier;
import java.io.File;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;

class VerifySigners {
    static final String ORIGINAL = "34ac36062329ad1c6719aac3e5130d499b2891769fa44ad9376782ba83470c24";
    static final String PRODUCTION = "b71b6b1b68a4e5f9b8f5108e1db2c20dcb78432d68937aef647d3de849188b7c";

    static void require(boolean ok, String message) {
        if (!ok) throw new SecurityException(message);
    }

    static <T> T only(List<T> signers, String scheme) {
        require(signers.size() == 1, "Expected exactly one " + scheme + " signer");
        return signers.get(0);
    }

    static void pin(X509Certificate cert, String expected, String label) throws Exception {
        var bytes = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        require(HexFormat.of().formatHex(bytes).equals(expected), "Unexpected signer: " + label);
    }

    public static void main(String[] args) throws Exception {
        boolean rotated = args[1].equals("rotated");
        boolean legacy = args[1].equals("legacy");
        require(legacy || rotated || args[1].equals("bridge"), "Unknown signing policy");
        var result = new ApkVerifier.Builder(new File(args[0])).build().verify();
        require(result.isVerified(), "Signature verification failed: " + result.getAllErrors());
        require(result.isVerifiedUsingV1Scheme() && result.isVerifiedUsingV2Scheme(), "Missing v1/v2");
        pin(only(result.getV1SchemeSigners(), "v1").getCertificate(), ORIGINAL, "v1");
        pin(only(result.getV2SchemeSigners(), "v2").getCertificate(), ORIGINAL, "v2");
        require(result.isVerifiedUsingV3Scheme() == !legacy, "Unexpected v3 status");
        require(result.isVerifiedUsingV31Scheme() == rotated, "Unexpected v3.1 status");
        if (!legacy) {
            var v3 = only(result.getV3SchemeSigners(), "v3");
            pin(v3.getCertificate(), ORIGINAL, "v3");
            require(v3.getMinSdkVersion() <= 28 && v3.getMaxSdkVersion() >= 32,
                    "Original v3 signer must cover Android 9 through 12L");
        }
        if (rotated) {
            var v31 = only(result.getV31SchemeSigners(), "v3.1");
            pin(v31.getCertificate(), PRODUCTION, "v3.1");
            require(v31.getMinSdkVersion() == 33 && !v31.getRotationTargetsDevRelease(),
                    "Rotation must start on stable API 33");
            var lineage = v31.getSigningCertificateLineage();
            require(lineage != null, "Missing proof of rotation");
            var certs = lineage.getCertificatesInLineage();
            require(certs.size() == 2, "Expected exactly two certificates in lineage");
            pin(certs.get(0), ORIGINAL, "lineage parent");
            pin(certs.get(1), PRODUCTION, "lineage child");
            var caps = lineage.getSignerCapabilities(certs.get(0));
            // AndroidX declares a signature permission for non-exported receivers.
            // Without permission continuity, an in-place update fails with DUPLICATE_PERMISSION.
            require(caps.hasInstalledData() && !caps.hasRollback() && !caps.hasSharedUid()
                    && caps.hasPermission() && !caps.hasAuth(), "Require only installed-data and permission");
        }
        pin(only(result.getSignerCertificates(), "current"), rotated ? PRODUCTION : ORIGINAL, "current");
    }
}

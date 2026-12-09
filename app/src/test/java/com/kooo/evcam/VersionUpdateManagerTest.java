package com.kooo.evcam;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class VersionUpdateManagerTest {
    @Test
    public void verifiesSignatureBeforeAcceptingReleaseForCurrentFlavor() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys = generator.generateKeyPair();
        String payload = "{\"track\":\"haoyue-l-2023\",\"versionCode\":156,\"versionName\":\"1.7.4\",\"tag\":\"v156\","
                + "\"flavor\":\"platform\",\"packageName\":\"com.kooo.evcam\",\"size\":123,"
                + "\"sha256\":\"" + "a".repeat(64) + "\"}";
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(payload.getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getEncoder().encodeToString(signer.sign());
        String publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        byte[] manifest = envelope(payload, signature);

        assertEquals(156, VersionUpdateManager.verifyManifest(manifest, publicKey,
                "platform", "com.kooo.evcam").versionCode);
        assertThrows(IOException.class, () -> VersionUpdateManager.verifyManifest(manifest, publicKey,
                "standard", "com.kooo.evcam"));
        assertThrows(IOException.class, () -> VersionUpdateManager.verifyManifest(
                envelope(payload.replace("156", "157"), signature), publicKey, "platform", "com.kooo.evcam"));
    }

    private static byte[] envelope(String payload, String signature) {
        String encoded = Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return ("{\"payload\":\"" + encoded + "\",\"signature\":\"" + signature + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }
}

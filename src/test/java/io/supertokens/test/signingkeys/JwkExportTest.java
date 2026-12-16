/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.test.signingkeys;

import com.google.gson.JsonObject;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningPrivateKey;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import org.junit.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static io.supertokens.test.signingkeys.SigningTestHelper.base64;
import static io.supertokens.test.signingkeys.SigningTestHelper.hex;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class JwkExportTest {
    private static final String FALCON_JWS_ALG = "https://supertokens.com/jose/alg/falcon-512-round3";

    // the DER that comes before the 32 key bytes in an Ed25519 SubjectPublicKeyInfo and PKCS#8 private key
    private static final String ED25519_SPKI_PREFIX = "302a300506032b6570032100";
    private static final String ED25519_PKCS8_PREFIX = "302e020100300506032b657004220420";

    @Test
    public void rs256Jwk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.RS256.generateKeyPair();
        JsonObject jwk = SigningAlgorithm.RS256.toJwk("s-2de612a5-a5ba-413e-9216-4c43e2e78c86",
                keyPair.getPublicKey());

        assertEquals(List.of("kty", "kid", "n", "e", "alg", "use"), members(jwk));
        assertEquals("RSA", jwk.get("kty").getAsString());
        assertEquals("s-2de612a5-a5ba-413e-9216-4c43e2e78c86", jwk.get("kid").getAsString());
        assertEquals("RS256", jwk.get("alg").getAsString());
        assertEquals("sig", jwk.get("use").getAsString());

        RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(keyPair.getPublicKey().getEncoded())));
        byte[] n = decodeBase64Url(jwk.get("n").getAsString());
        // no sign byte in front of the modulus
        assertEquals(256, n.length);
        assertEquals(publicKey.getModulus(), new BigInteger(1, n));
        assertEquals("AQAB", jwk.get("e").getAsString());

        assertEquals("{\"kty\":\"RSA\",\"kid\":\"s-2de612a5-a5ba-413e-9216-4c43e2e78c86\",\"n\":\""
                + jwk.get("n").getAsString() + "\",\"e\":\"AQAB\",\"alg\":\"RS256\",\"use\":\"sig\"}", jwk.toString());
    }

    @Test
    public void es256Jwk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
        JsonObject jwk = SigningAlgorithm.ES256.toJwk("d-1700000000000", keyPair.getPublicKey());

        assertEquals(List.of("kty", "kid", "crv", "x", "y", "alg", "use"), members(jwk));
        assertEquals("EC", jwk.get("kty").getAsString());
        assertEquals("d-1700000000000", jwk.get("kid").getAsString());
        assertEquals("P-256", jwk.get("crv").getAsString());
        assertEquals("ES256", jwk.get("alg").getAsString());
        assertEquals("sig", jwk.get("use").getAsString());

        ECPublicKey publicKey = ecPublicKey(keyPair.getPublicKey());
        byte[] x = decodeBase64Url(jwk.get("x").getAsString());
        byte[] y = decodeBase64Url(jwk.get("y").getAsString());
        assertEquals(32, x.length);
        assertEquals(32, y.length);
        assertEquals(43, jwk.get("x").getAsString().length());
        assertEquals(43, jwk.get("y").getAsString().length());
        assertEquals(publicKey.getW().getAffineX(), new BigInteger(1, x));
        assertEquals(publicKey.getW().getAffineY(), new BigInteger(1, y));

        assertEquals("{\"kty\":\"EC\",\"kid\":\"d-1700000000000\",\"crv\":\"P-256\",\"x\":\""
                + jwk.get("x").getAsString() + "\",\"y\":\"" + jwk.get("y").getAsString()
                + "\",\"alg\":\"ES256\",\"use\":\"sig\"}", jwk.toString());
    }

    @Test
    public void es256JwkKeepsLeadingZeroBytesOfXAndY() throws Exception {
        // One coordinate in 256 starts with a zero byte, and BigInteger drops it. RFC 7518 section 6.2.1.2 wants the
        // full 32 bytes, and a verifier that gets 31 rejects the key.
        boolean foundX = false;
        boolean foundY = false;
        for (int i = 0; i < 50000 && !(foundX && foundY); i++) {
            KeyPair jcaKeyPair = SigningTestHelper.generateEcKeyPair("secp256r1");
            ECPublicKey jcaPublicKey = (ECPublicKey) jcaKeyPair.getPublic();
            boolean shortX = jcaPublicKey.getW().getAffineX().bitLength() <= 248;
            boolean shortY = jcaPublicKey.getW().getAffineY().bitLength() <= 248;
            if (!shortX && !shortY) {
                continue;
            }

            SigningPublicKey publicKey = SigningAlgorithm.ES256.parsePublicKey(base64(jcaPublicKey.getEncoded()));
            JsonObject jwk = SigningAlgorithm.ES256.toJwk("kid", publicKey);
            byte[] x = decodeBase64Url(jwk.get("x").getAsString());
            byte[] y = decodeBase64Url(jwk.get("y").getAsString());
            assertEquals(32, x.length);
            assertEquals(32, y.length);
            assertEquals(jcaPublicKey.getW().getAffineX(), new BigInteger(1, x));
            assertEquals(jcaPublicKey.getW().getAffineY(), new BigInteger(1, y));
            if (shortX) {
                assertEquals(0, x[0]);
                foundX = true;
            }
            if (shortY) {
                assertEquals(0, y[0]);
                foundY = true;
            }
        }
        assertTrue("No key with a leading zero byte in x", foundX);
        assertTrue("No key with a leading zero byte in y", foundY);
    }

    @Test
    public void ed25519Jwk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ED25519.generateKeyPair();
        JsonObject jwk = SigningAlgorithm.ED25519.toJwk("d-1700000000000", keyPair.getPublicKey());

        assertEquals(List.of("kty", "kid", "crv", "x", "alg", "use"), members(jwk));
        assertEquals("OKP", jwk.get("kty").getAsString());
        assertEquals("d-1700000000000", jwk.get("kid").getAsString());
        assertEquals("Ed25519", jwk.get("crv").getAsString());
        // the fully specified identifier, never "EdDSA"
        assertEquals("Ed25519", jwk.get("alg").getAsString());
        assertEquals("sig", jwk.get("use").getAsString());

        // x is the last 32 bytes of the SubjectPublicKeyInfo
        byte[] spki = Base64.getDecoder().decode(keyPair.getPublicKey().getEncoded());
        assertEquals(44, spki.length);
        assertArrayEquals(hex(ED25519_SPKI_PREFIX), Arrays.copyOf(spki, 12));
        assertEquals(43, jwk.get("x").getAsString().length());
        assertArrayEquals(Arrays.copyOfRange(spki, 12, 44), decodeBase64Url(jwk.get("x").getAsString()));

        assertEquals("{\"kty\":\"OKP\",\"kid\":\"d-1700000000000\",\"crv\":\"Ed25519\",\"x\":\""
                + jwk.get("x").getAsString() + "\",\"alg\":\"Ed25519\",\"use\":\"sig\"}", jwk.toString());
    }

    @Test
    public void ed25519JwkMatchesTheRfc8037Encoding() throws Exception {
        // RFC 8037 appendix A.1 and A.2: the key pair
        String rfcD = "nWGxne_9WmC6hEr0kuwsxERJxWl7MmkZcDusAxyuf2A";
        String rfcX = "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo";
        // RFC 8037 appendix A.4: a JWS that key signed, whose header is {"alg":"EdDSA"}
        String rfcSigningInput = "eyJhbGciOiJFZERTQSJ9.RXhhbXBsZSBvZiBFZDI1NTE5IHNpZ25pbmc";
        String rfcSignature = "hgyY0il_MGCjP0JzlnLWG1PPOt7-09PGcvMg3AIbQR6dWbhijcNR4ki4iylGjg5BhVsPt9g7sVvpAr_MuM0KAg";

        SigningPublicKey publicKey = SigningAlgorithm.ED25519.parsePublicKey(
                base64(concat(hex(ED25519_SPKI_PREFIX), decodeBase64Url(rfcX))));
        SigningPrivateKey privateKey = SigningAlgorithm.ED25519.parsePrivateKey(
                base64(concat(hex(ED25519_PKCS8_PREFIX), decodeBase64Url(rfcD))));

        // the export gives the RFC's "x" for the RFC's key
        JsonObject jwk = SigningAlgorithm.ED25519.toJwk("kid", publicKey);
        assertEquals(rfcX, jwk.get("x").getAsString());
        assertEquals("OKP", jwk.get("kty").getAsString());
        assertEquals("Ed25519", jwk.get("crv").getAsString());

        // the RFC's signature verifies, and signing is deterministic, so the RFC's key gives the RFC's signature
        byte[] signingInput = rfcSigningInput.getBytes(StandardCharsets.UTF_8);
        assertTrue(SigningAlgorithm.ED25519.verify(signingInput, decodeBase64Url(rfcSignature), publicKey));
        assertEquals(rfcSignature, Base64.getUrlEncoder().withoutPadding()
                .encodeToString(SigningAlgorithm.ED25519.getJwtAlgorithm(privateKey).sign(signingInput)));

        // as a token it is still rejected: its header says "EdDSA", which the core neither writes nor reads
        assertFalse(SigningAlgorithm.verifyJws(rfcSigningInput + "." + rfcSignature, publicKey));
    }

    @Test
    public void falconJwk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        JsonObject jwk = SigningAlgorithm.FALCON_R3.toJwk("d-1700000000000", keyPair.getPublicKey());

        assertEquals(List.of("kty", "kid", "pub", "alg", "use"), members(jwk));
        assertEquals("AKP", jwk.get("kty").getAsString());
        assertEquals("d-1700000000000", jwk.get("kid").getAsString());
        assertEquals(FALCON_JWS_ALG, jwk.get("alg").getAsString());
        assertEquals("sig", jwk.get("use").getAsString());

        // pub is the stored public key, all 897 bytes of it, header byte included
        byte[] pub = decodeBase64Url(jwk.get("pub").getAsString());
        assertEquals(897, pub.length);
        assertEquals(0x09, pub[0]);
        assertEquals(1196, jwk.get("pub").getAsString().length());
        assertArrayEquals(Base64.getDecoder().decode(keyPair.getPublicKey().getEncoded()), pub);

        assertEquals("{\"kty\":\"AKP\",\"kid\":\"d-1700000000000\",\"pub\":\"" + jwk.get("pub").getAsString()
                + "\",\"alg\":\"" + FALCON_JWS_ALG + "\",\"use\":\"sig\"}", jwk.toString());
    }

    @Test
    public void noJwkCarriesPrivateKeyMaterial() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            JsonObject jwk = algorithm.toJwk("kid", keyPair.getPublicKey());

            // the private members of RFC 7518 (RSA and EC), RFC 8037 (OKP) and of the AKP key type
            for (String member : new String[]{"d", "p", "q", "dp", "dq", "qi", "oth", "priv", "seed", "k"}) {
                assertFalse(algorithm.getName() + " exports " + member, jwk.has(member));
            }

            // a key parsed from the public half alone exports the same JWK: nothing of the private half is used
            assertEquals(jwk.toString(), algorithm.toJwk("kid",
                    algorithm.parsePublicKey(keyPair.getPublicKey().getEncoded())).toString());
        }
    }

    @Test
    public void binaryMembersAreBase64UrlWithoutPadding() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            // a few keys each, so that every base64 alphabet difference gets its chance
            for (int i = 0; i < 5; i++) {
                JsonObject jwk = algorithm.toJwk("kid", algorithm.generateKeyPair().getPublicKey());
                for (String member : new String[]{"n", "e", "x", "y", "pub"}) {
                    if (!jwk.has(member)) {
                        continue;
                    }
                    String value = jwk.get(member).getAsString();
                    assertTrue(algorithm.getName() + " " + member, value.matches("[A-Za-z0-9_-]+"));
                }
            }
        }
    }

    @Test
    public void kidIsWrittenAsGiven() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningPublicKey publicKey = algorithm.generateKeyPair().getPublicKey();
            for (String kid : new String[]{"s-2de612a5-a5ba-413e-9216-4c43e2e78c86", "d-1700000000000", "",
                    "a \"quoted\" kid"}) {
                JsonObject jwk = algorithm.toJwk(kid, publicKey);
                assertNotNull(jwk.get("kid"));
                assertEquals(kid, jwk.get("kid").getAsString());
            }
        }
    }

    private static List<String> members(JsonObject jwk) {
        return new ArrayList<>(jwk.keySet());
    }

    private static byte[] decodeBase64Url(String value) {
        assertFalse(value.contains("="));
        return Base64.getUrlDecoder().decode(value);
    }

    private static ECPublicKey ecPublicKey(SigningPublicKey publicKey) throws Exception {
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey.getEncoded())));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }
}

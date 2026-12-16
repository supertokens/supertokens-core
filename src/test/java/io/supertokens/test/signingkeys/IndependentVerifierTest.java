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
import com.google.gson.JsonParser;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import org.bouncycastle.asn1.nist.NISTNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.RSAKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.signers.RSADigestSigner;
import org.junit.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

import static io.supertokens.test.signingkeys.SigningTestHelper.createJws;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tokens the core signs with RS256, ES256 and Ed25519, verified by Bouncy Castle from nothing but the exported JWK,
 * as a JSON string. Neither the JDK's providers nor any of the core's own verification code takes part, so a mistake
 * in the JWK export or in the signature format can't cancel itself out.
 *
 * <p>
 * Falcon-R3 has its independent checks in {@link FalconR3Test}: the NIST known-answer vectors and a token signed by
 * another implementation.
 * </p>
 */
public class IndependentVerifierTest {

    @Test
    public void bouncyCastleVerifiesRs256TokensFromTheJwkAlone() throws Exception {
        for (int i = 0; i < 3; i++) {
            SigningKeyPair keyPair = SigningAlgorithm.RS256.generateKeyPair();
            String jwk = SigningAlgorithm.RS256.toJwk("kid-" + i, keyPair.getPublicKey()).toString();
            String jws = createJws(keyPair, "kid-" + i);

            assertTrue(verifyWithBouncyCastle(jws, jwk));
            assertFalse(verifyWithBouncyCastle(tamperedWith(jws), jwk));
            assertFalse(verifyWithBouncyCastle(jws,
                    SigningAlgorithm.RS256.toJwk("kid-" + i, SigningAlgorithm.RS256.generateKeyPair().getPublicKey())
                            .toString()));
        }
    }

    @Test
    public void bouncyCastleVerifiesEs256TokensFromTheJwkAlone() throws Exception {
        for (int i = 0; i < 50; i++) {
            SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
            String jwk = SigningAlgorithm.ES256.toJwk("kid-" + i, keyPair.getPublicKey()).toString();
            String jws = createJws(keyPair, "kid-" + i);

            assertTrue(verifyWithBouncyCastle(jws, jwk));
            assertFalse(verifyWithBouncyCastle(tamperedWith(jws), jwk));
            assertFalse(verifyWithBouncyCastle(jws,
                    SigningAlgorithm.ES256.toJwk("kid-" + i, SigningAlgorithm.ES256.generateKeyPair().getPublicKey())
                            .toString()));
        }
    }

    @Test
    public void bouncyCastleVerifiesEd25519TokensFromTheJwkAlone() throws Exception {
        for (int i = 0; i < 50; i++) {
            SigningKeyPair keyPair = SigningAlgorithm.ED25519.generateKeyPair();
            String jwk = SigningAlgorithm.ED25519.toJwk("kid-" + i, keyPair.getPublicKey()).toString();
            String jws = createJws(keyPair, "kid-" + i);

            assertTrue(verifyWithBouncyCastle(jws, jwk));
            assertFalse(verifyWithBouncyCastle(tamperedWith(jws), jwk));
            assertFalse(verifyWithBouncyCastle(jws, SigningAlgorithm.ED25519.toJwk("kid-" + i,
                    SigningAlgorithm.ED25519.generateKeyPair().getPublicKey()).toString()));
        }
    }

    /**
     * A JWS verifier that knows nothing of the core: it reads the JWK and the token as text, and uses Bouncy
     * Castle's lightweight API.
     */
    private static boolean verifyWithBouncyCastle(String jws, String jwkJson) throws Exception {
        JsonObject jwk = JsonParser.parseString(jwkJson).getAsJsonObject();
        String[] parts = jws.split("\\.");
        assertEquals(3, parts.length);
        JsonObject header = JsonParser.parseString(
                new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8)).getAsJsonObject();
        byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
        byte[] signature = Base64.getUrlDecoder().decode(parts[2]);

        // what any verifier checks before it uses a key from a JWKS
        assertEquals(header.get("kid").getAsString(), jwk.get("kid").getAsString());
        assertEquals(header.get("alg").getAsString(), jwk.get("alg").getAsString());
        assertEquals("sig", jwk.get("use").getAsString());

        String kty = jwk.get("kty").getAsString();
        String alg = jwk.get("alg").getAsString();
        if (kty.equals("RSA") && alg.equals("RS256")) {
            RSAKeyParameters publicKey = new RSAKeyParameters(false, unsigned(jwk, "n"), unsigned(jwk, "e"));
            RSADigestSigner verifier = new RSADigestSigner(new SHA256Digest());
            verifier.init(false, publicKey);
            verifier.update(signingInput, 0, signingInput.length);
            return verifier.verifySignature(signature);
        }

        if (kty.equals("EC") && alg.equals("ES256")) {
            assertEquals("P-256", jwk.get("crv").getAsString());
            // RFC 7518 section 6.2.1.2: the coordinates are the full 32 bytes
            assertEquals(32, bytes(jwk, "x").length);
            assertEquals(32, bytes(jwk, "y").length);
            X9ECParameters p256 = NISTNamedCurves.getByName("P-256");
            ECDomainParameters domain = new ECDomainParameters(p256.getCurve(), p256.getG(), p256.getN(),
                    p256.getH());
            // createPoint and the key's constructor check that the point is on the curve
            ECPublicKeyParameters publicKey = new ECPublicKeyParameters(
                    p256.getCurve().createPoint(unsigned(jwk, "x"), unsigned(jwk, "y")), domain);

            // RFC 7518 section 3.4: the signature is R || S, 32 bytes each
            assertEquals(64, signature.length);
            ECDSASigner verifier = new ECDSASigner();
            verifier.init(false, publicKey);
            return verifier.verifySignature(MessageDigest.getInstance("SHA-256").digest(signingInput),
                    new BigInteger(1, Arrays.copyOfRange(signature, 0, 32)),
                    new BigInteger(1, Arrays.copyOfRange(signature, 32, 64)));
        }

        if (kty.equals("OKP") && alg.equals("Ed25519")) {
            assertEquals("Ed25519", jwk.get("crv").getAsString());
            // RFC 8037 section 2: the 32-byte public key of RFC 8032
            assertEquals(32, bytes(jwk, "x").length);
            Ed25519PublicKeyParameters publicKey = new Ed25519PublicKeyParameters(bytes(jwk, "x"), 0);
            Ed25519Signer verifier = new Ed25519Signer();
            verifier.init(false, publicKey);
            verifier.update(signingInput, 0, signingInput.length);
            return verifier.verifySignature(signature);
        }

        throw new AssertionError("No independent verifier for the JWK " + jwkJson);
    }

    private static byte[] bytes(JsonObject jwk, String member) {
        String value = jwk.get(member).getAsString();
        assertTrue(value.matches("[A-Za-z0-9_-]+"));
        return Base64.getUrlDecoder().decode(value);
    }

    private static BigInteger unsigned(JsonObject jwk, String member) {
        return new BigInteger(1, bytes(jwk, member));
    }

    /**
     * The same token with one character of the payload changed.
     */
    private static String tamperedWith(String jws) {
        String[] parts = jws.split("\\.");
        char[] payload = parts[1].toCharArray();
        payload[0] = payload[0] == 'e' ? 'f' : 'e';
        return parts[0] + "." + new String(payload) + "." + parts[2];
    }
}

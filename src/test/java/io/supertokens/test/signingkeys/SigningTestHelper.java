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

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningOperationCounters;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.pqc.crypto.falcon.FalconKeyGenerationParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconKeyPairGenerator;
import org.bouncycastle.pqc.crypto.falcon.FalconParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconPrivateKeyParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconPublicKeyParameters;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

/**
 * Shared by the signing-algorithm tests: tokens made through java-jwt's {@code JWTCreator}, JWS parts, keys of types
 * the algorithms must reject, and test resources.
 */
final class SigningTestHelper {
    static final String PAYLOAD = "{\"sub\":\"7c1a4f4e-5f1c-4b61-9d36-0d1f4c9a2b11\",\"iat\":1700000000,"
            + "\"exp\":1700003600}";

    private SigningTestHelper() {
    }

    /**
     * A JWS made the way the core makes tokens: java-jwt's {@code JWTCreator}, with a "kid".
     */
    static String createJws(SigningKeyPair keyPair, String kid) {
        return createJws(keyPair.getAlgorithm().getJwtAlgorithm(keyPair.getPrivateKey()), kid);
    }

    static String createJws(Algorithm algorithm, String kid) {
        return JWT.create().withKeyId(kid).withPayload(PAYLOAD).sign(algorithm);
    }

    static JsonObject header(String jws) {
        return JsonParser.parseString(new String(Base64.getUrlDecoder().decode(jws.split("\\.")[0]),
                StandardCharsets.UTF_8)).getAsJsonObject();
    }

    static byte[] signingInput(String jws) {
        return jws.substring(0, jws.lastIndexOf('.')).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] signature(String jws) {
        return Base64.getUrlDecoder().decode(jws.substring(jws.lastIndexOf('.') + 1));
    }

    static String withSignature(String jws, byte[] signature) {
        return jws.substring(0, jws.lastIndexOf('.') + 1)
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    }

    /**
     * Asserts that verification fails, and that the signature was turned down by the core's own checks: neither
     * {@code java.security.Signature} nor Bouncy Castle saw it.
     */
    static void assertRejectedBeforeLibrary(SigningAlgorithm algorithm, byte[] signingInput, byte[] signature,
                                            SigningPublicKey publicKey) {
        long before = SigningOperationCounters.getLibraryVerificationCount();
        assertFalse(algorithm.verify(signingInput, signature, publicKey));
        assertEquals(before, SigningOperationCounters.getLibraryVerificationCount());
    }

    /**
     * Asserts that verification fails, and that it was the library that said no: the core's own checks let the
     * signature through.
     */
    static void assertRejectedByLibrary(SigningAlgorithm algorithm, byte[] signingInput, byte[] signature,
                                        SigningPublicKey publicKey) {
        long before = SigningOperationCounters.getLibraryVerificationCount();
        assertFalse(algorithm.verify(signingInput, signature, publicKey));
        assertEquals(before + 1, SigningOperationCounters.getLibraryVerificationCount());
    }

    static KeyPair generateJcaKeyPair(String algorithm) throws Exception {
        return KeyPairGenerator.getInstance(algorithm).generateKeyPair();
    }

    static KeyPair generateEcKeyPair(String curve) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    /**
     * The stored format ({@code <base64 SPKI>|<base64 PKCS#8>}) of any JCA key pair.
     */
    static String toStoredString(KeyPair keyPair) {
        return base64(keyPair.getPublic().getEncoded()) + "|" + base64(keyPair.getPrivate().getEncoded());
    }

    /**
     * A Falcon-1024 key pair in the round-3 encodings: a public key of 1793 bytes starting 0x0A, and a private key of
     * 2305 bytes starting 0x5A.
     *
     * @return the public key and the private key
     */
    static byte[][] generateFalcon1024KeyPair() {
        FalconKeyPairGenerator generator = new FalconKeyPairGenerator();
        generator.init(new FalconKeyGenerationParameters(new SecureRandom(), FalconParameters.falcon_1024));
        AsymmetricCipherKeyPair keyPair = generator.generateKeyPair();
        byte[] publicKey = prepend((byte) 0x0A, ((FalconPublicKeyParameters) keyPair.getPublic()).getH());
        byte[] privateKey = prepend((byte) 0x5A, ((FalconPrivateKeyParameters) keyPair.getPrivate()).getEncoded());
        assertEquals(1793, publicKey.length);
        assertEquals(2305, privateKey.length);
        return new byte[][]{publicKey, privateKey};
    }

    static byte[] prepend(byte first, byte[] rest) {
        byte[] result = new byte[rest.length + 1];
        result[0] = first;
        System.arraycopy(rest, 0, result, 1, rest.length);
        return result;
    }

    static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    static byte[] hex(String hex) {
        assertEquals(0, hex.length() % 2);
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return result;
    }

    static String readResource(String name) throws IOException {
        try (InputStream in = SigningTestHelper.class.getResourceAsStream("/signingkeys/" + name)) {
            assertNotNull("Missing test resource " + name, in);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

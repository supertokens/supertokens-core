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
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import org.junit.Assume;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Measures, for each signing algorithm: key generation, signing and verifying a session-sized token, and how long that
 * token is. Skipped unless asked for:
 *
 * <pre>
 * ./gradlew :supertokens-core:test --tests '*SigningAlgorithmBenchmark' -DsigningBenchmark=true
 * </pre>
 */
public class SigningAlgorithmBenchmark {
    private static final int WARM_UP_OPERATIONS = 2000;
    private static final int OPERATIONS = 10000;

    // A v5 access token signed with a dynamic key: the header has "kid", "typ", "version" and "alg".
    private static final String KID = "d-1700000000000";
    private static final int PAYLOAD_BYTES = 557;

    @Test
    public void benchmark() throws Exception {
        Assume.assumeTrue("Set -DsigningBenchmark=true to run the benchmark",
                Boolean.getBoolean("signingBenchmark"));

        String payload = sessionSizedPayload();
        StringBuilder table = new StringBuilder();
        table.append("| Algorithm | Key generation (ms) | Sign (µs) | Verify (µs) | Header (chars) | Token (chars) |")
                .append('\n');
        table.append("|---|---|---|---|---|---|\n");
        String falconSignatureLengths = null;

        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            // key generation
            int keyPairs = algorithm == SigningAlgorithm.RS256 ? 30 : 300;
            for (int i = 0; i < keyPairs / 10; i++) {
                algorithm.generateKeyPair();
            }
            long start = System.nanoTime();
            SigningKeyPair keyPair = null;
            for (int i = 0; i < keyPairs; i++) {
                keyPair = algorithm.generateKeyPair();
            }
            double keyGenerationMs = (System.nanoTime() - start) / 1e6 / keyPairs;

            // signing, with the algorithm object built once from the parsed key, as a key cache would hold it
            Algorithm jwtAlgorithm = algorithm.getJwtAlgorithm(keyPair.getPrivateKey());
            String[] tokens = new String[OPERATIONS];
            for (int i = 0; i < WARM_UP_OPERATIONS; i++) {
                tokens[0] = sign(jwtAlgorithm, payload);
            }
            start = System.nanoTime();
            for (int i = 0; i < OPERATIONS; i++) {
                tokens[i] = sign(jwtAlgorithm, payload);
            }
            double signMicros = (System.nanoTime() - start) / 1e3 / OPERATIONS;

            // verifying, each token once
            for (int i = 0; i < WARM_UP_OPERATIONS; i++) {
                assertTrue(SigningAlgorithm.verifyJws(tokens[i], keyPair.getPublicKey()));
            }
            start = System.nanoTime();
            boolean allValid = true;
            for (int i = 0; i < OPERATIONS; i++) {
                allValid &= SigningAlgorithm.verifyJws(tokens[i], keyPair.getPublicKey());
            }
            double verifyMicros = (System.nanoTime() - start) / 1e3 / OPERATIONS;
            assertTrue(allValid);

            // lengths
            int headerChars = tokens[0].indexOf('.');
            int minToken = Integer.MAX_VALUE;
            int maxToken = 0;
            long totalToken = 0;
            int minSignature = Integer.MAX_VALUE;
            int maxSignature = 0;
            long totalSignature = 0;
            for (String token : tokens) {
                minToken = Math.min(minToken, token.length());
                maxToken = Math.max(maxToken, token.length());
                totalToken += token.length();
                int signatureLength = SigningTestHelper.signature(token).length;
                minSignature = Math.min(minSignature, signatureLength);
                maxSignature = Math.max(maxSignature, signatureLength);
                totalSignature += signatureLength;
            }
            assertEquals(PAYLOAD_BYTES,
                    java.util.Base64.getUrlDecoder().decode(tokens[0].split("\\.")[1]).length);

            String tokenChars;
            if (algorithm == SigningAlgorithm.FALCON_R3) {
                tokenChars = String.format(Locale.ROOT, "%.0f (min %d, max %d)", (double) totalToken / OPERATIONS,
                        minToken, maxToken);
                falconSignatureLengths = String.format(Locale.ROOT,
                        "Falcon-R3 signature length over %d signatures: min %d, mean %.1f, max %d bytes", OPERATIONS,
                        minSignature, (double) totalSignature / OPERATIONS, maxSignature);
                assertEquals(147, headerChars);
                assertTrue(minSignature >= 617 && maxSignature <= 689);
                assertTrue(maxToken <= 1811);
            } else {
                // the other signatures have one length
                assertEquals(minToken, maxToken);
                tokenChars = String.valueOf(minToken);
                assertEquals(algorithm == SigningAlgorithm.ED25519 ? 90 : 87, headerChars);
                assertEquals(algorithm == SigningAlgorithm.RS256 ? 1174 : algorithm == SigningAlgorithm.ES256 ? 918
                        : 921, minToken);
            }

            table.append(String.format(Locale.ROOT, "| %s | %.2f | %.0f | %.0f | %d | %s |\n", algorithm.getName(),
                    keyGenerationMs, signMicros, verifyMicros, headerChars, tokenChars));
        }

        System.out.println();
        System.out.println("Signing benchmark: " + System.getProperty("java.vm.name") + " "
                + System.getProperty("java.version") + ", " + System.getProperty("os.arch") + ", "
                + Runtime.getRuntime().availableProcessors() + " processors, single thread; mean of " + OPERATIONS
                + " operations after " + WARM_UP_OPERATIONS + " warm-up operations; payload of " + PAYLOAD_BYTES
                + " bytes");
        System.out.println();
        System.out.print(table);
        System.out.println();
        System.out.println(falconSignatureLengths);
        System.out.println();
    }

    private static String sign(Algorithm jwtAlgorithm, String payload) {
        return JWT.create().withKeyId(KID).withHeader(Map.of("version", "5")).withPayload(payload).sign(jwtAlgorithm);
    }

    /**
     * A typical v5 access token payload, 557 bytes of JSON: the session's own claims (335 bytes), the issuer, and the
     * claims the email verification, roles and MFA recipes add.
     */
    private static String sessionSizedPayload() {
        String payload = "{\"sub\":\"7c1a4f4e-5f1c-4b61-9d36-0d1f4c9a2b11\",\"exp\":1700003600,\"iat\":1700000000,"
                + "\"tId\":\"public\",\"rsub\":\"7c1a4f4e-5f1c-4b61-9d36-0d1f4c9a2b11\","
                + "\"sessionHandle\":\"0b6f8d0e-3c41-4a6c-8f65-6f3a5d1b9e42\","
                + "\"refreshTokenHash1\":\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\","
                + "\"parentRefreshTokenHash1\":null,\"antiCsrfToken\":null,\"iss\":\"https://example.com/auth\","
                + "\"st-ev\":{\"v\":true,\"t\":1700000000000},"
                + "\"st-role\":{\"v\":[\"editor\"],\"t\":1700000000000},"
                + "\"st-perm\":{\"v\":[\"read\",\"write\"],\"t\":1700000000000},"
                + "\"st-mfa\":{\"c\":{\"emailpassword\":1700000000000},\"v\":true}}";
        assertEquals(PAYLOAD_BYTES, payload.getBytes(StandardCharsets.UTF_8).length);
        return payload;
    }
}
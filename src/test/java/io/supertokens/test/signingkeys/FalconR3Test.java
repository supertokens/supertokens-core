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

import com.auth0.jwt.algorithms.Algorithm;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningOperationCounters;
import io.supertokens.signingkeys.algorithms.SigningPrivateKey;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.supertokens.test.signingkeys.SigningTestHelper.assertRejectedBeforeLibrary;
import static io.supertokens.test.signingkeys.SigningTestHelper.assertRejectedByLibrary;
import static io.supertokens.test.signingkeys.SigningTestHelper.base64;
import static io.supertokens.test.signingkeys.SigningTestHelper.createJws;
import static io.supertokens.test.signingkeys.SigningTestHelper.header;
import static io.supertokens.test.signingkeys.SigningTestHelper.hex;
import static io.supertokens.test.signingkeys.SigningTestHelper.signature;
import static io.supertokens.test.signingkeys.SigningTestHelper.signingInput;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class FalconR3Test {
    private static final String FALCON_JWS_ALG = "https://supertokens.com/jose/alg/falcon-512-round3";

    // a signature is the header byte and the 40-byte nonce, and then the compressed body
    private static final int BODY_OFFSET = 41;

    // ---------------------------------------------------------------- pair check

    @Test
    public void pairCheckTellsWhetherTheTwoHalvesBelongTogether() throws Exception {
        SigningKeyPair first = SigningAlgorithm.FALCON_R3.generateKeyPair();
        SigningKeyPair second = SigningAlgorithm.FALCON_R3.generateKeyPair();
        assertTrue(SigningAlgorithm.falconKeyPairMatches(first));
        assertTrue(SigningAlgorithm.falconKeyPairMatches(second));
        assertTrue(SigningAlgorithm.falconKeyPairMatches(
                SigningAlgorithm.FALCON_R3.parseKeyPair(first.toStoredString())));

        // A key made of the public half of one pair and the private half of another parses: nothing in the two
        // encodings ties them together. Only the pair check finds out.
        SigningKeyPair mismatched = SigningAlgorithm.FALCON_R3.parseKeyPair(
                first.getPublicKey().getEncoded() + "|" + second.getPrivateKey().getEncoded());
        assertEquals(first.getPublicKey(), mismatched.getPublicKey());
        assertEquals(second.getPrivateKey(), mismatched.getPrivateKey());
        assertFalse(SigningAlgorithm.falconKeyPairMatches(mismatched));

        // it signs with the wrong private key: fine for the second public key, not for its own
        String jws = createJws(mismatched, "kid");
        assertFalse(SigningAlgorithm.verifyJws(jws, mismatched.getPublicKey()));
        assertTrue(SigningAlgorithm.verifyJws(jws, second.getPublicKey()));
    }

    @Test
    public void pairCheckIsForFalconKeysOnly() throws Exception {
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{SigningAlgorithm.RS256, SigningAlgorithm.ES256,
                SigningAlgorithm.ED25519}) {
            try {
                SigningAlgorithm.falconKeyPairMatches(algorithm.generateKeyPair());
                fail("The Falcon pair check ran on a " + algorithm.getName() + " key");
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    @Test
    public void pairCheckRejectsAPrivateHalfThatIsNoFalconKeyWithoutSigning() throws Exception {
        // Well framed (1281 bytes starting 0x59), but f, g and F are no private key: they do not satisfy the NTRU
        // equation fG - gF = q. Bouncy Castle's signer does not stop on such a key, so the pair check has to
        // tell without signing.
        SigningKeyPair real = SigningAlgorithm.FALCON_R3.generateKeyPair();
        String realPublicHalf = real.getPublicKey().getEncoded();
        byte[] realPrivateHalf = Base64.getDecoder().decode(real.getPrivateKey().getEncoded());
        Map<String, String> storedKeys = new LinkedHashMap<>();

        // every coefficient of f, g and F is -1
        byte[] allOnes = new byte[1281];
        Arrays.fill(allOnes, (byte) 0xFF);
        allOnes[0] = 0x59;
        storedKeys.put("f = g = F = -1...", realPublicHalf + "|" + base64(allOnes));

        // the same with the public half that goes with f = g, which is h = 1
        byte[] publicOne = new byte[897];
        publicOne[0] = 0x09;
        publicOne[2] = 0x04;
        storedKeys.put("f = g = F = -1..., h = 1", base64(publicOne) + "|" + base64(allOnes));

        // a real key's f and g, with F = 0
        byte[] zeroF = Arrays.copyOf(realPrivateHalf, 1281);
        Arrays.fill(zeroF, 769, 1281, (byte) 0);
        storedKeys.put("F = 0", realPublicHalf + "|" + base64(zeroF));

        // a real key's f and g, with F = f
        byte[] fAsF = Arrays.copyOf(realPrivateHalf, 1281);
        for (int i = 0, bits = 0, accumulator = 0, next = 1; i < 512; i++) {
            // f is 512 values of 6 bits, two's complement; F is one byte each
            while (bits < 6) {
                accumulator = (accumulator << 8) | (realPrivateHalf[next++] & 0xFF);
                bits += 8;
            }
            bits -= 6;
            fAsF[769 + i] = (byte) (((accumulator >>> bits) & 0x3F) << 26 >> 26);
        }
        storedKeys.put("F = f", realPublicHalf + "|" + base64(fAsF));

        ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
            // a daemon, so that a pair check that does not return can't keep the test JVM alive
            Thread thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        });
        try {
            for (Map.Entry<String, String> storedKey : storedKeys.entrySet()) {
                // parsing only looks at the lengths and the header bytes
                SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.parseKeyPair(storedKey.getValue());

                long signatures = SigningOperationCounters.getFalconSignatureCount();
                Future<Boolean> matches = executor.submit(() -> SigningAlgorithm.falconKeyPairMatches(keyPair));
                try {
                    assertFalse(storedKey.getKey(), matches.get(30, TimeUnit.SECONDS));
                } catch (TimeoutException e) {
                    fail("The pair check did not return within 30 seconds for " + storedKey.getKey());
                }
                assertEquals(storedKey.getKey(), signatures, SigningOperationCounters.getFalconSignatureCount());
            }
        } finally {
            executor.shutdownNow();
        }

        // the real key is fine, and its check still costs one signature
        long signatures = SigningOperationCounters.getFalconSignatureCount();
        assertTrue(SigningAlgorithm.falconKeyPairMatches(SigningAlgorithm.FALCON_R3.parseKeyPair(
                real.toStoredString())));
        assertEquals(signatures + 1, SigningOperationCounters.getFalconSignatureCount());
    }

    // ---------------------------------------------------------------- what costs a Falcon signature

    @Test
    public void parsingAFalconKeyRunsNoFalconSignature() throws Exception {
        long count = SigningOperationCounters.getFalconSignatureCount();

        // generating a key signs nothing
        SigningKeyPair generated = SigningAlgorithm.FALCON_R3.generateKeyPair();
        assertEquals(count, SigningOperationCounters.getFalconSignatureCount());

        // parsing signs nothing, and verifies nothing
        long verifications = SigningOperationCounters.getLibraryVerificationCount();
        String stored = generated.toStoredString();
        SigningKeyPair parsed = null;
        for (int i = 0; i < 10; i++) {
            parsed = SigningAlgorithm.FALCON_R3.parseKeyPair(stored);
            SigningAlgorithm.FALCON_R3.parsePublicKey(generated.getPublicKey().getEncoded());
            SigningAlgorithm.FALCON_R3.parsePrivateKey(generated.getPrivateKey().getEncoded());
        }
        assertNotNull(parsed);
        assertEquals(count, SigningOperationCounters.getFalconSignatureCount());
        assertEquals(verifications, SigningOperationCounters.getLibraryVerificationCount());

        // neither does building the java-jwt algorithm or exporting the JWK
        Algorithm jwtAlgorithm = SigningAlgorithm.FALCON_R3.getJwtAlgorithm(parsed.getPrivateKey());
        SigningAlgorithm.FALCON_R3.toJwk("kid", parsed.getPublicKey());
        assertEquals(count, SigningOperationCounters.getFalconSignatureCount());

        // a token costs exactly one Falcon signature
        String jws = createJws(jwtAlgorithm, "kid");
        assertEquals(count + 1, SigningOperationCounters.getFalconSignatureCount());
        createJws(jwtAlgorithm, "kid");
        assertEquals(count + 2, SigningOperationCounters.getFalconSignatureCount());

        // verifying costs none
        assertTrue(SigningAlgorithm.verifyJws(jws, parsed.getPublicKey()));
        assertEquals(count + 2, SigningOperationCounters.getFalconSignatureCount());

        // the pair check is the one place that signs without making a token: one signature
        assertTrue(SigningAlgorithm.falconKeyPairMatches(parsed));
        assertEquals(count + 3, SigningOperationCounters.getFalconSignatureCount());

        // the other algorithms never count as one
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{SigningAlgorithm.RS256, SigningAlgorithm.ES256,
                SigningAlgorithm.ED25519}) {
            createJws(algorithm.generateKeyPair(), "kid");
        }
        assertEquals(count + 3, SigningOperationCounters.getFalconSignatureCount());
    }

    @Test
    public void falconSignaturesAreRandomised() throws Exception {
        // each signature draws a fresh 40-byte nonce
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        byte[] first = signature(createJws(keyPair, "kid"));
        byte[] second = signature(createJws(keyPair, "kid"));
        assertFalse(Arrays.equals(Arrays.copyOfRange(first, 1, BODY_OFFSET),
                Arrays.copyOfRange(second, 1, BODY_OFFSET)));
    }

    // ---------------------------------------------------------------- malformed signatures

    @Test
    public void signatureWithANonZeroUnusedBitIsRejectedByBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        Algorithm jwtAlgorithm = SigningAlgorithm.FALCON_R3.getJwtAlgorithm(keyPair.getPrivateKey());
        byte[] input = "header.payload".getBytes(StandardCharsets.UTF_8);

        // Every coefficient ends in a 1 bit, so the lowest 1 bit of the last byte ends the last coefficient and the
        // bits below it are unused. A signature whose last byte is even has at least one unused bit.
        byte[] valid = null;
        for (int i = 0; i < 1000 && (valid == null || (valid[valid.length - 1] & 0x01) != 0); i++) {
            valid = jwtAlgorithm.sign(input);
        }
        assertEquals(0, valid[valid.length - 1] & 0x01);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(input, valid, keyPair.getPublicKey()));

        byte[] malformed = valid.clone();
        malformed[malformed.length - 1] |= 0x01;
        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, malformed, keyPair.getPublicKey());
    }

    @Test
    public void signatureWithAMinusZeroCoefficientIsRejectedByBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        Algorithm jwtAlgorithm = SigningAlgorithm.FALCON_R3.getJwtAlgorithm(keyPair.getPrivateKey());
        byte[] input = "header.payload".getBytes(StandardCharsets.UTF_8);

        // A coefficient is a sign bit, the low 7 bits, and the high bits in unary: zeros ended by a one. Zero is
        // 0 0000000 1, so a signature whose first coefficient is zero has a first body byte of 0x00 and then a 1 bit.
        // About one signature in four hundred does.
        byte[] valid = null;
        for (int i = 0; i < 50000; i++) {
            byte[] candidate = jwtAlgorithm.sign(input);
            if (candidate[BODY_OFFSET] == 0x00 && (candidate[BODY_OFFSET + 1] & 0x80) != 0) {
                valid = candidate;
                break;
            }
        }
        assertNotNull("No signature with a first coefficient of zero", valid);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(input, valid, keyPair.getPublicKey()));

        // the same coefficient with the sign bit set: "-0", which the format forbids because it would give a
        // signature a second encoding
        byte[] malformed = valid.clone();
        malformed[BODY_OFFSET] = (byte) 0x80;
        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, malformed, keyPair.getPublicKey());
    }

    @Test
    public void signatureWithItsLastByteRemovedIsRejectedByBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        Algorithm jwtAlgorithm = SigningAlgorithm.FALCON_R3.getJwtAlgorithm(keyPair.getPrivateKey());
        byte[] input = "header.payload".getBytes(StandardCharsets.UTF_8);

        // long enough that the shortened signature still passes the core's own length check
        byte[] valid = null;
        for (int i = 0; i < 1000 && (valid == null || valid.length < 618); i++) {
            valid = jwtAlgorithm.sign(input);
        }
        assertTrue(valid.length >= 618);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(input, valid, keyPair.getPublicKey()));

        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, valid.length - 1),
                keyPair.getPublicKey());
    }

    @Test
    public void signatureWithAZeroByteAppendedIsRejectedByBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        Algorithm jwtAlgorithm = SigningAlgorithm.FALCON_R3.getJwtAlgorithm(keyPair.getPrivateKey());
        byte[] input = "header.payload".getBytes(StandardCharsets.UTF_8);

        // short enough that the lengthened signature still passes the core's own length check
        byte[] valid = null;
        for (int i = 0; i < 1000 && (valid == null || valid.length > 688); i++) {
            valid = jwtAlgorithm.sign(input);
        }
        assertTrue(valid.length <= 688);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(input, valid, keyPair.getPublicKey()));

        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, valid.length + 1),
                keyPair.getPublicKey());
    }

    // ---------------------------------------------------------------- NIST known-answer vectors

    @Test
    public void firstTenNistKnownAnswerVectorsVerify() throws Exception {
        // The first 10 vectors of falcon512-KAT.rsp of the round-3 submission package, unchanged.
        List<Map<String, String>> vectors = readKnownAnswerVectors("falcon512-KAT-first10.rsp");
        assertEquals(10, vectors.size());

        for (int i = 0; i < vectors.size(); i++) {
            Map<String, String> vector = vectors.get(i);
            assertEquals(String.valueOf(i), vector.get("count"));
            byte[] message = hex(vector.get("msg"));
            byte[] publicKeyBytes = hex(vector.get("pk"));
            byte[] privateKeyBytes = hex(vector.get("sk"));
            byte[] signedMessage = hex(vector.get("sm"));
            assertEquals(Integer.parseInt(vector.get("mlen")), message.length);
            assertEquals(Integer.parseInt(vector.get("smlen")), signedMessage.length);

            // the keys of the vectors are in the encodings the core stores
            assertEquals(897, publicKeyBytes.length);
            assertEquals(0x09, publicKeyBytes[0]);
            assertEquals(1281, privateKeyBytes.length);
            assertEquals(0x59, privateKeyBytes[0]);
            SigningPublicKey publicKey = SigningAlgorithm.FALCON_R3.parsePublicKey(base64(publicKeyBytes));
            SigningPrivateKey privateKey = SigningAlgorithm.FALCON_R3.parsePrivateKey(base64(privateKeyBytes));

            assertArrayEquals(message, Arrays.copyOfRange(signedMessage, 42, 42 + message.length));
            byte[] detached = toDetachedSignature(signedMessage, message.length);
            assertTrue(detached.length >= 617 && detached.length <= 689);

            assertTrue("vector " + i, SigningAlgorithm.FALCON_R3.verify(message, detached, publicKey));

            // one message byte changed
            for (int position : new int[]{0, message.length / 2, message.length - 1}) {
                byte[] changed = message.clone();
                changed[position] ^= 0x01;
                assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, changed, detached, publicKey);
            }

            // the signature as it is in the signed message, without the conversion, is not a JWS signature
            assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, message,
                    SigningTestHelper.prepend((byte) 0x29, Arrays.copyOfRange(detached, 1, detached.length)),
                    publicKey);

            // the vector's private key signs for its public key
            SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.parseKeyPair(
                    base64(publicKeyBytes) + "|" + base64(privateKeyBytes));
            assertEquals(privateKey, keyPair.getPrivateKey());
            assertTrue(SigningAlgorithm.falconKeyPairMatches(keyPair));
            assertTrue(SigningAlgorithm.verifyJws(createJws(keyPair, "kat-" + i), publicKey));
        }

        // and a vector's signature does not verify with another vector's key
        Map<String, String> first = vectors.get(0);
        byte[] message = hex(first.get("msg"));
        byte[] detached = toDetachedSignature(hex(first.get("sm")), message.length);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(message, detached,
                SigningAlgorithm.FALCON_R3.parsePublicKey(base64(hex(first.get("pk"))))));
        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, message, detached,
                SigningAlgorithm.FALCON_R3.parsePublicKey(base64(hex(vectors.get(1).get("pk")))));
    }

    // ---------------------------------------------------------------- fixtures

    @Test
    public void tokenSignedByAnIndependentImplementationVerifies() throws Exception {
        // Written by stress-tests/src/signing/generateFalconR3Fixture.ts with @noble/post-quantum's falcon512: a key
        // pair in the stored format, and a JWS that implementation signed with it.
        JsonObject fixture = JsonParser.parseString(SigningTestHelper.readResource("falcon-r3-noble-fixture.json"))
                .getAsJsonObject();
        String jws = fixture.get("jws").getAsString();

        long signatures = SigningOperationCounters.getFalconSignatureCount();
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.parseKeyPair(fixture.get("key").getAsString());
        assertEquals(FALCON_JWS_ALG, header(jws).get("alg").getAsString());
        assertEquals(fixture.get("kid").getAsString(), header(jws).get("kid").getAsString());

        assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
        assertEquals(signatures, SigningOperationCounters.getFalconSignatureCount());

        // one byte of the payload changed
        byte[] input = signingInput(jws);
        input[input.length - 1] ^= 0x01;
        assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, signature(jws), keyPair.getPublicKey());

        // its private key is one the core can sign with
        assertTrue(SigningAlgorithm.falconKeyPairMatches(keyPair));
        assertTrue(SigningAlgorithm.verifyJws(createJws(keyPair, "kid"), keyPair.getPublicKey()));
    }

    @Test
    public void storedKeyAndTheTokenItSignedStillWork() throws Exception {
        // A key this code generated and stored, and a token it signed with that key (Bouncy Castle 1.85). If a
        // Bouncy Castle upgrade ever changes an encoding, this fails before any deployment's stored keys do.
        JsonObject fixture = JsonParser.parseString(SigningTestHelper.readResource("falcon-r3-stored-key.json"))
                .getAsJsonObject();
        String stored = fixture.get("key").getAsString();
        String jws = fixture.get("jws").getAsString();

        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.parseKeyPair(stored);
        assertEquals(stored, keyPair.toStoredString());
        assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
        assertEquals(FALCON_JWS_ALG, header(jws).get("alg").getAsString());
        assertEquals(fixture.get("kid").getAsString(), header(jws).get("kid").getAsString());

        // the JWK it was published as
        assertEquals(fixture.get("jwk").getAsJsonObject().toString(),
                SigningAlgorithm.FALCON_R3.toJwk(fixture.get("kid").getAsString(), keyPair.getPublicKey())
                        .toString());

        // and the key still signs
        assertTrue(SigningAlgorithm.falconKeyPairMatches(keyPair));
        String again = createJws(keyPair, fixture.get("kid").getAsString());
        assertTrue(SigningAlgorithm.verifyJws(again, keyPair.getPublicKey()));
        // same header and payload, a new signature
        assertEquals(jws.substring(0, jws.lastIndexOf('.')), again.substring(0, again.lastIndexOf('.')));
        assertFalse(Arrays.equals(signature(jws), signature(again)));

        // the public half on its own is all a verifier needs
        assertTrue(SigningAlgorithm.verifyJws(jws,
                SigningAlgorithm.FALCON_R3.parsePublicKey(stored.substring(0, stored.indexOf('|')))));
    }

    // ---------------------------------------------------------------- helpers

    /**
     * A NIST signed message is: the signature length (2 bytes, big-endian), the nonce (40 bytes), the message, and the
     * signature, which is the byte 0x29 and the compressed body. The detached signature a JWS carries is: the byte
     * 0x39, the nonce, and the same compressed body.
     */
    private static byte[] toDetachedSignature(byte[] signedMessage, int messageLength) {
        int signatureLength = ((signedMessage[0] & 0xFF) << 8) | (signedMessage[1] & 0xFF);
        int signatureOffset = 2 + 40 + messageLength;
        assertEquals(signatureOffset + signatureLength, signedMessage.length);
        assertEquals(0x29, signedMessage[signatureOffset]);

        byte[] detached = new byte[1 + 40 + signatureLength - 1];
        detached[0] = 0x39;
        System.arraycopy(signedMessage, 2, detached, 1, 40);
        System.arraycopy(signedMessage, signatureOffset + 1, detached, BODY_OFFSET, signatureLength - 1);
        return detached;
    }

    /**
     * Reads a NIST .rsp file: blocks of "name = value" lines, each block starting with "count".
     */
    private static List<Map<String, String>> readKnownAnswerVectors(String resource) throws Exception {
        List<Map<String, String>> vectors = new ArrayList<>();
        Map<String, String> current = null;
        for (String line : SigningTestHelper.readResource(resource).split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int separator = line.indexOf(" = ");
            assertTrue(separator > 0);
            String name = line.substring(0, separator);
            if (name.equals("count")) {
                current = new HashMap<>();
                vectors.add(current);
            }
            assertNotNull(current);
            current.put(name, line.substring(separator + 3));
        }
        return vectors;
    }
}

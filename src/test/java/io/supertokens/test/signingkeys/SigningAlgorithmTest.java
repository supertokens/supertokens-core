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
import com.auth0.jwt.interfaces.DecodedJWT;
import com.google.gson.JsonObject;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;
import io.supertokens.signingkeys.algorithms.SignatureChecks;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningOperationCounters;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import io.supertokens.utils.Utils;
import org.junit.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static io.supertokens.test.signingkeys.SigningTestHelper.base64;
import static io.supertokens.test.signingkeys.SigningTestHelper.createJws;
import static io.supertokens.test.signingkeys.SigningTestHelper.header;
import static io.supertokens.test.signingkeys.SigningTestHelper.signature;
import static io.supertokens.test.signingkeys.SigningTestHelper.signingInput;
import static io.supertokens.test.signingkeys.SigningTestHelper.withSignature;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SigningAlgorithmTest {
    private static final String FALCON_JWS_ALG = "https://supertokens.com/jose/alg/falcon-512-round3";

    // ---------------------------------------------------------------- names

    @Test
    public void namesAndJwsIdentifiers() {
        assertEquals(4, SigningAlgorithm.values().length);

        assertEquals("RS256", SigningAlgorithm.RS256.getName());
        assertEquals("RS256", SigningAlgorithm.RS256.getJwsAlg());

        assertEquals("ES256", SigningAlgorithm.ES256.getName());
        assertEquals("ES256", SigningAlgorithm.ES256.getJwsAlg());

        assertEquals("Ed25519", SigningAlgorithm.ED25519.getName());
        assertEquals("Ed25519", SigningAlgorithm.ED25519.getJwsAlg());

        assertEquals("Falcon-R3", SigningAlgorithm.FALCON_R3.getName());
        assertEquals(FALCON_JWS_ALG, SigningAlgorithm.FALCON_R3.getJwsAlg());
    }

    @Test
    public void lookupByNameIgnoresCase() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            assertSame(algorithm, SigningAlgorithm.fromName(algorithm.getName()));
            assertSame(algorithm, SigningAlgorithm.fromName(algorithm.getName().toLowerCase()));
            assertSame(algorithm, SigningAlgorithm.fromName(algorithm.getName().toUpperCase()));
        }
        assertSame(SigningAlgorithm.ED25519, SigningAlgorithm.fromName("eD25519"));
        assertSame(SigningAlgorithm.FALCON_R3, SigningAlgorithm.fromName("falcon-r3"));

        // the aliases are not names, and neither are the enum constants
        for (String unknown : new String[]{"EdDSA", FALCON_JWS_ALG, "FALCON_R3", "Falcon", "RS512", "none", "",
                " RS256", null}) {
            try {
                SigningAlgorithm.fromName(unknown);
                fail("Found an algorithm for the name " + unknown);
            } catch (UnsupportedJWTSigningAlgorithmException ignored) {
            }
        }
    }

    @Test
    public void lookupByJwsIdentifierIsExact() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            assertSame(algorithm, SigningAlgorithm.fromJwsAlg(algorithm.getJwsAlg()));
        }

        for (String unknown : new String[]{"rs256", "es256", "ed25519", "ED25519", "EdDSA", "Falcon-R3",
                FALCON_JWS_ALG.toUpperCase(), FALCON_JWS_ALG + "/", "none", "", null}) {
            try {
                SigningAlgorithm.fromJwsAlg(unknown);
                fail("Found an algorithm for the JWS identifier " + unknown);
            } catch (UnsupportedJWTSigningAlgorithmException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- keys

    @Test
    public void keyRoundTrip() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair generated = algorithm.generateKeyPair();
            assertSame(algorithm, generated.getAlgorithm());
            assertSame(algorithm, generated.getPublicKey().getAlgorithm());
            assertSame(algorithm, generated.getPrivateKey().getAlgorithm());

            String stored = generated.toStoredString();
            assertEquals(generated.getPublicKey().getEncoded() + "|" + generated.getPrivateKey().getEncoded(),
                    stored);

            SigningKeyPair parsed = algorithm.parseKeyPair(stored);
            assertEquals(stored, parsed.toStoredString());
            assertEquals(generated.getPublicKey(), parsed.getPublicKey());
            assertEquals(generated.getPrivateKey(), parsed.getPrivateKey());
            assertEquals(generated.getPublicKey(), algorithm.parsePublicKey(generated.getPublicKey().getEncoded()));
            assertEquals(generated.getPrivateKey(),
                    algorithm.parsePrivateKey(generated.getPrivateKey().getEncoded()));

            // the parsed halves are the same key as the generated ones, in both directions
            String fromGenerated = createJws(generated, "kid-1");
            String fromParsed = createJws(parsed, "kid-1");
            assertTrue(SigningAlgorithm.verifyJws(fromGenerated, parsed.getPublicKey()));
            assertTrue(SigningAlgorithm.verifyJws(fromParsed, generated.getPublicKey()));

            // the key material never shows up in a log line
            assertFalse(generated.toString().contains(generated.getPrivateKey().getEncoded()));
            assertFalse(generated.getPrivateKey().toString().contains(generated.getPrivateKey().getEncoded()));
        }
    }

    @Test
    public void storedFormats() throws Exception {
        Base64.Decoder decoder = Base64.getDecoder();

        // RS256: X.509 SubjectPublicKeyInfo and PKCS#8 of an RSA 2048 key with e = 65537
        {
            SigningKeyPair keyPair = SigningAlgorithm.RS256.generateKeyPair();
            KeyFactory factory = KeyFactory.getInstance("RSA");
            RSAPublicKey publicKey = (RSAPublicKey) factory.generatePublic(
                    new X509EncodedKeySpec(decoder.decode(keyPair.getPublicKey().getEncoded())));
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) factory.generatePrivate(
                    new PKCS8EncodedKeySpec(decoder.decode(keyPair.getPrivateKey().getEncoded())));
            assertEquals(2048, publicKey.getModulus().bitLength());
            assertEquals(BigInteger.valueOf(65537), publicKey.getPublicExponent());
            assertEquals(publicKey.getModulus(), privateKey.getModulus());
        }

        // ES256: the same two encodings of a P-256 key
        {
            SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
            KeyFactory factory = KeyFactory.getInstance("EC");
            ECPublicKey publicKey = (ECPublicKey) factory.generatePublic(
                    new X509EncodedKeySpec(decoder.decode(keyPair.getPublicKey().getEncoded())));
            factory.generatePrivate(new PKCS8EncodedKeySpec(decoder.decode(keyPair.getPrivateKey().getEncoded())));
            assertEquals(256, publicKey.getParams().getCurve().getField().getFieldSize());
            assertEquals(new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16),
                    publicKey.getParams().getOrder());
        }

        // Ed25519: the same two encodings; the SubjectPublicKeyInfo is always 44 bytes
        {
            SigningKeyPair keyPair = SigningAlgorithm.ED25519.generateKeyPair();
            KeyFactory factory = KeyFactory.getInstance("Ed25519");
            byte[] spki = decoder.decode(keyPair.getPublicKey().getEncoded());
            assertEquals(44, spki.length);
            factory.generatePublic(new X509EncodedKeySpec(spki));
            factory.generatePrivate(new PKCS8EncodedKeySpec(decoder.decode(keyPair.getPrivateKey().getEncoded())));
        }

        // Falcon-R3: the round-3 encodings
        {
            SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
            byte[] publicKey = decoder.decode(keyPair.getPublicKey().getEncoded());
            byte[] privateKey = decoder.decode(keyPair.getPrivateKey().getEncoded());
            assertEquals(897, publicKey.length);
            assertEquals(0x09, publicKey[0]);
            assertEquals(1281, privateKey.length);
            assertEquals(0x59, privateKey[0]);
        }
    }

    @Test
    public void rs256KeysWithTheLegacySeparatorStillParse() throws Exception {
        // old dynamic keys were stored as <public>;<private>, and Utils.PubPriKey still reads both forms
        SigningKeyPair keyPair = SigningAlgorithm.RS256.generateKeyPair();
        String legacy = keyPair.getPublicKey().getEncoded() + ";" + keyPair.getPrivateKey().getEncoded();
        SigningKeyPair parsed = SigningAlgorithm.RS256.parseKeyPair(legacy);
        assertEquals(keyPair.getPublicKey(), parsed.getPublicKey());
        assertEquals(keyPair.getPrivateKey(), parsed.getPrivateKey());

        // the other algorithms never had that form
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{SigningAlgorithm.ES256, SigningAlgorithm.ED25519,
                SigningAlgorithm.FALCON_R3}) {
            SigningKeyPair other = algorithm.generateKeyPair();
            assertParseKeyPairFails(algorithm,
                    other.getPublicKey().getEncoded() + ";" + other.getPrivateKey().getEncoded());
        }
    }

    @Test
    public void parseRejectsKeysOfAnotherTypeCurveOrParameterSet() throws Exception {
        KeyPair rsa = SigningTestHelper.generateJcaKeyPair("RSA");
        KeyPair p256 = SigningTestHelper.generateEcKeyPair("secp256r1");
        KeyPair p384 = SigningTestHelper.generateEcKeyPair("secp384r1");
        KeyPair p521 = SigningTestHelper.generateEcKeyPair("secp521r1");
        KeyPair ed25519 = SigningTestHelper.generateJcaKeyPair("Ed25519");
        KeyPair ed448 = SigningTestHelper.generateJcaKeyPair("Ed448");
        KeyPair x25519 = SigningTestHelper.generateJcaKeyPair("X25519");
        SigningKeyPair falcon = SigningAlgorithm.FALCON_R3.generateKeyPair();

        // the keys themselves are fine
        SigningAlgorithm.RS256.parseKeyPair(SigningTestHelper.toStoredString(rsa));
        SigningAlgorithm.ES256.parseKeyPair(SigningTestHelper.toStoredString(p256));
        SigningAlgorithm.ED25519.parseKeyPair(SigningTestHelper.toStoredString(ed25519));

        // ES256: wrong curve, wrong type
        assertKeyRejected(SigningAlgorithm.ES256, p384);
        assertKeyRejected(SigningAlgorithm.ES256, p521);
        assertKeyRejected(SigningAlgorithm.ES256, rsa);
        assertKeyRejected(SigningAlgorithm.ES256, ed25519);
        assertParseKeyPairFails(SigningAlgorithm.ES256, falcon.toStoredString());

        // Ed25519: wrong type, wrong curve
        assertKeyRejected(SigningAlgorithm.ED25519, rsa);
        assertKeyRejected(SigningAlgorithm.ED25519, p256);
        assertKeyRejected(SigningAlgorithm.ED25519, ed448);
        assertKeyRejected(SigningAlgorithm.ED25519, x25519);
        assertParseKeyPairFails(SigningAlgorithm.ED25519, falcon.toStoredString());

        // RS256: wrong type
        assertKeyRejected(SigningAlgorithm.RS256, p256);
        assertKeyRejected(SigningAlgorithm.RS256, ed25519);
        assertParseKeyPairFails(SigningAlgorithm.RS256, falcon.toStoredString());

        // Falcon-R3: wrong type
        assertKeyRejected(SigningAlgorithm.FALCON_R3, rsa);
        assertKeyRejected(SigningAlgorithm.FALCON_R3, p256);
        assertKeyRejected(SigningAlgorithm.FALCON_R3, ed25519);

        // a public half that is right and a private half that is not, and the other way around
        assertParseKeyPairFails(SigningAlgorithm.ES256,
                base64(p256.getPublic().getEncoded()) + "|" + base64(p384.getPrivate().getEncoded()));
        assertParseKeyPairFails(SigningAlgorithm.ES256,
                base64(p384.getPublic().getEncoded()) + "|" + base64(p256.getPrivate().getEncoded()));
        assertParseKeyPairFails(SigningAlgorithm.ED25519,
                base64(ed25519.getPublic().getEncoded()) + "|" + base64(rsa.getPrivate().getEncoded()));
        assertParseKeyPairFails(SigningAlgorithm.ED25519,
                base64(rsa.getPublic().getEncoded()) + "|" + base64(ed25519.getPrivate().getEncoded()));

        // a private key where the public key belongs, and the other way around
        assertParsePublicKeyFails(SigningAlgorithm.ES256, base64(p256.getPrivate().getEncoded()));
        assertParsePrivateKeyFails(SigningAlgorithm.ES256, base64(p256.getPublic().getEncoded()));
        assertParsePublicKeyFails(SigningAlgorithm.ED25519, base64(ed25519.getPrivate().getEncoded()));
        assertParsePrivateKeyFails(SigningAlgorithm.ED25519, base64(ed25519.getPublic().getEncoded()));
    }

    @Test
    public void es256ParseChecksThePublicPointAndThePrivateValue() throws Exception {
        ECPublicKey generated = (ECPublicKey) SigningTestHelper.generateEcKeyPair("secp256r1").getPublic();
        ECParameterSpec curve = generated.getParams();
        BigInteger p = ((ECFieldFp) curve.getCurve().getField()).getP();
        BigInteger n = curve.getOrder();
        assertEquals(SignatureChecks.P256_ORDER, n);
        BigInteger x = generated.getW().getAffineX();
        BigInteger y = generated.getW().getAffineY();
        BigInteger one = BigInteger.ONE;

        // ---- public keys: all of them are well-formed P-256 keys, only the point differs
        // a point of the curve, and its negative
        SigningAlgorithm.ES256.parsePublicKey(p256PublicKey(generated, x, y));
        SigningAlgorithm.ES256.parsePublicKey(p256PublicKey(generated, x, p.subtract(y)));
        // off the curve
        assertParsePublicKeyFails(SigningAlgorithm.ES256, p256PublicKey(generated, x, y.add(one).mod(p)));
        assertParsePublicKeyFails(SigningAlgorithm.ES256, p256PublicKey(generated, x.add(one).mod(p), y));
        assertParsePublicKeyFails(SigningAlgorithm.ES256, p256PublicKey(generated, y, x));
        assertParsePublicKeyFails(SigningAlgorithm.ES256, p256PublicKey(generated, BigInteger.ZERO, BigInteger.ZERO));
        // (0, sqrt(b)) is a point of the curve. With x = p instead of 0 the equation still holds mod p, but the
        // coordinate is out of range.
        BigInteger rootOfB = curve.getCurve().getB().modPow(p.add(one).shiftRight(2), p);
        assertEquals(curve.getCurve().getB(), rootOfB.multiply(rootOfB).mod(p));
        SigningAlgorithm.ES256.parsePublicKey(p256PublicKey(generated, BigInteger.ZERO, rootOfB));
        assertParsePublicKeyFails(SigningAlgorithm.ES256, p256PublicKey(generated, p, rootOfB));

        // ---- private keys: all of them are well-formed P-256 keys, only the value s differs
        assertParsePrivateKeyFails(SigningAlgorithm.ES256, p256PrivateKey(BigInteger.ZERO));
        assertParsePrivateKeyFails(SigningAlgorithm.ES256, p256PrivateKey(n));
        assertParsePrivateKeyFails(SigningAlgorithm.ES256, p256PrivateKey(n.add(one)));
        assertParsePrivateKeyFails(SigningAlgorithm.ES256, p256PrivateKey(one.shiftLeft(256).subtract(one)));

        // the smallest and the largest allowed values work. Their public keys are the generator G, and -G.
        BigInteger gx = curve.getGenerator().getAffineX();
        BigInteger gy = curve.getGenerator().getAffineY();
        SigningKeyPair smallest = SigningAlgorithm.ES256.parseKeyPair(
                p256PublicKey(generated, gx, gy) + "|" + p256PrivateKey(one));
        SigningKeyPair largest = SigningAlgorithm.ES256.parseKeyPair(
                p256PublicKey(generated, gx, p.subtract(gy)) + "|" + p256PrivateKey(n.subtract(one)));
        for (SigningKeyPair keyPair : new SigningKeyPair[]{smallest, largest}) {
            String jws = createJws(keyPair, "kid");
            assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
        }
        assertFalse(SigningAlgorithm.verifyJws(createJws(smallest, "kid"), largest.getPublicKey()));
    }

    @Test
    public void parseRejectsFalconKeysOfAnotherParameterSetOrLength() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        String publicHalf = keyPair.getPublicKey().getEncoded();
        String privateHalf = keyPair.getPrivateKey().getEncoded();
        byte[] publicKey = Base64.getDecoder().decode(publicHalf);
        byte[] privateKey = Base64.getDecoder().decode(privateHalf);

        // Falcon-1024
        byte[][] falcon1024 = SigningTestHelper.generateFalcon1024KeyPair();
        assertEquals(0x0A, falcon1024[0][0]);
        assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, base64(falcon1024[0]));
        assertParsePrivateKeyFails(SigningAlgorithm.FALCON_R3, base64(falcon1024[1]));
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, base64(falcon1024[0]) + "|" + base64(falcon1024[1]));
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, base64(falcon1024[0]) + "|" + privateHalf);
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, publicHalf + "|" + base64(falcon1024[1]));

        // truncated, and too long
        assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(publicKey, 896)));
        assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(publicKey, 898)));
        assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(publicKey, 1)));
        assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, "");
        assertParsePrivateKeyFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(privateKey, 1280)));
        assertParsePrivateKeyFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(privateKey, 1282)));
        assertParsePrivateKeyFails(SigningAlgorithm.FALCON_R3, "");
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, base64(Arrays.copyOf(publicKey, 896)) + "|" + privateHalf);
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, publicHalf + "|" + base64(Arrays.copyOf(privateKey, 1280)));

        // the right length with another header byte: 0x0A is Falcon-1024, 0x5A its private key, 0x08 Falcon-256
        for (byte header : new byte[]{0x0A, 0x08, 0x00, 0x59, 0x39}) {
            byte[] changed = publicKey.clone();
            changed[0] = header;
            assertParsePublicKeyFails(SigningAlgorithm.FALCON_R3, base64(changed));
        }
        for (byte header : new byte[]{0x5A, 0x58, 0x00, 0x09, 0x39}) {
            byte[] changed = privateKey.clone();
            changed[0] = header;
            assertParsePrivateKeyFails(SigningAlgorithm.FALCON_R3, base64(changed));
        }

        // the halves the wrong way around
        assertParseKeyPairFails(SigningAlgorithm.FALCON_R3, privateHalf + "|" + publicHalf);
    }

    @Test
    public void parseRejectsMalformedStoredStrings() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            String publicHalf = keyPair.getPublicKey().getEncoded();
            String privateHalf = keyPair.getPrivateKey().getEncoded();

            assertParseKeyPairFails(algorithm, null);
            assertParseKeyPairFails(algorithm, "");
            assertParseKeyPairFails(algorithm, "|");
            assertParseKeyPairFails(algorithm, publicHalf);
            assertParseKeyPairFails(algorithm, publicHalf + "|");
            assertParseKeyPairFails(algorithm, "|" + privateHalf);
            assertParseKeyPairFails(algorithm, publicHalf + "|" + privateHalf + "|" + privateHalf);
            assertParseKeyPairFails(algorithm, "not base64!|" + privateHalf);
            assertParseKeyPairFails(algorithm, publicHalf + "|not base64!");
            // the stored prefix of the follow-up work is not part of this format
            assertParseKeyPairFails(algorithm, algorithm.getName() + ":" + publicHalf + "|" + privateHalf);

            assertParsePublicKeyFails(algorithm, null);
            assertParsePrivateKeyFails(algorithm, null);
            assertParsePublicKeyFails(algorithm, base64(new byte[]{1, 2, 3}));
            assertParsePrivateKeyFails(algorithm, base64(new byte[]{1, 2, 3}));
        }
    }

    // ---------------------------------------------------------------- signing

    @Test
    public void signAndVerifyRoundTripThroughJwtCreator() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            SigningKeyPair otherKeyPair = algorithm.generateKeyPair();

            Algorithm jwtAlgorithm = algorithm.getJwtAlgorithm(keyPair.getPrivateKey());
            assertEquals(algorithm.getJwsAlg(), jwtAlgorithm.getName());

            String jws = createJws(jwtAlgorithm, "d-1700000000000");

            // the header is what JWTCreator writes for any algorithm
            JsonObject header = header(jws);
            assertEquals(algorithm.getJwsAlg(), header.get("alg").getAsString());
            assertEquals("d-1700000000000", header.get("kid").getAsString());
            assertEquals("JWT", header.get("typ").getAsString());
            assertEquals(3, header.size());

            // java-jwt can read it back, and the claims are the ones that went in
            DecodedJWT decoded = JWT.decode(jws);
            assertEquals(algorithm.getJwsAlg(), decoded.getAlgorithm());
            assertEquals("d-1700000000000", decoded.getKeyId());
            assertEquals("7c1a4f4e-5f1c-4b61-9d36-0d1f4c9a2b11", decoded.getSubject());

            byte[] signingInput = signingInput(jws);
            byte[] signature = signature(jws);
            assertSignatureFraming(algorithm, signature);

            assertTrue(algorithm.verify(signingInput, signature, keyPair.getPublicKey()));
            assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));

            // another key of the same algorithm
            assertFalse(algorithm.verify(signingInput, signature, otherKeyPair.getPublicKey()));
            assertFalse(SigningAlgorithm.verifyJws(jws, otherKeyPair.getPublicKey()));

            // a changed payload
            byte[] changedInput = signingInput.clone();
            changedInput[changedInput.length - 1] ^= 0x01;
            assertFalse(algorithm.verify(changedInput, signature, keyPair.getPublicKey()));
            String[] parts = jws.split("\\.");
            String changedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    SigningTestHelper.PAYLOAD.replace("7c1a4f4e", "8c1a4f4e").getBytes(StandardCharsets.UTF_8));
            assertFalse(SigningAlgorithm.verifyJws(parts[0] + "." + changedPayload + "." + parts[2],
                    keyPair.getPublicKey()));

            // a changed signature
            byte[] changedSignature = signature.clone();
            changedSignature[changedSignature.length / 2] ^= 0x01;
            assertFalse(algorithm.verify(signingInput, changedSignature, keyPair.getPublicKey()));
            assertFalse(SigningAlgorithm.verifyJws(withSignature(jws, changedSignature), keyPair.getPublicKey()));

            // nothing to verify
            assertFalse(algorithm.verify(signingInput, new byte[0], keyPair.getPublicKey()));
            assertFalse(algorithm.verify(signingInput, null, keyPair.getPublicKey()));
            assertFalse(algorithm.verify(null, signature, keyPair.getPublicKey()));
            assertFalse(algorithm.verify(signingInput, signature, null));
        }
    }

    @Test
    public void signingKeepsExtraHeaderClaims() throws Exception {
        // session tokens carry a "version" header claim; it must survive for every algorithm
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            String jws = JWT.create().withKeyId("s-1").withHeader(Map.of("version", "5"))
                    .withPayload(SigningTestHelper.PAYLOAD)
                    .sign(algorithm.getJwtAlgorithm(keyPair.getPrivateKey()));
            JsonObject header = header(jws);
            assertEquals("5", header.get("version").getAsString());
            assertEquals(algorithm.getJwsAlg(), header.get("alg").getAsString());
            assertEquals("JWT", header.get("typ").getAsString());
            assertEquals("s-1", header.get("kid").getAsString());
            assertTrue(SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
        }
    }

    @Test
    public void newJwtAlgorithmsOnlySign() throws Exception {
        for (SigningAlgorithm algorithm : new SigningAlgorithm[]{SigningAlgorithm.ED25519,
                SigningAlgorithm.FALCON_R3}) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            Algorithm jwtAlgorithm = algorithm.getJwtAlgorithm(keyPair.getPrivateKey());
            assertEquals(algorithm.getJwsAlg(), jwtAlgorithm.getName());
            // the exact spelling, never "EdDSA" and never upper-cased
            assertNotEquals("EdDSA", jwtAlgorithm.getName());

            DecodedJWT decoded = JWT.decode(createJws(jwtAlgorithm, "kid"));
            try {
                jwtAlgorithm.verify(decoded);
                fail("The java-jwt algorithm of " + algorithm.getName() + " verified a token");
            } catch (UnsupportedOperationException ignored) {
            }

            // both of java-jwt's sign methods sign the same input
            byte[] headerBytes = "header".getBytes(StandardCharsets.UTF_8);
            byte[] payloadBytes = "payload".getBytes(StandardCharsets.UTF_8);
            byte[] input = "header.payload".getBytes(StandardCharsets.UTF_8);
            assertTrue(algorithm.verify(input, jwtAlgorithm.sign(headerBytes, payloadBytes),
                    keyPair.getPublicKey()));
            assertTrue(algorithm.verify(input, jwtAlgorithm.sign(input), keyPair.getPublicKey()));
        }
    }

    @Test
    public void aKeyOnlyWorksWithItsOwnAlgorithm() throws Exception {
        Map<SigningAlgorithm, SigningKeyPair> keyPairs = generateOneKeyPairPerAlgorithm();
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            for (SigningAlgorithm keyAlgorithm : SigningAlgorithm.values()) {
                if (algorithm == keyAlgorithm) {
                    continue;
                }
                SigningKeyPair keyPair = keyPairs.get(keyAlgorithm);
                String jws = createJws(keyPair, "kid");

                // verify() of one algorithm with a key of another
                SigningTestHelper.assertRejectedBeforeLibrary(algorithm, signingInput(jws), signature(jws),
                        keyPair.getPublicKey());

                try {
                    algorithm.getJwtAlgorithm(keyPair.getPrivateKey());
                    fail(algorithm.getName() + " signs with a " + keyAlgorithm.getName() + " key");
                } catch (IllegalArgumentException ignored) {
                }
                try {
                    algorithm.toJwk("kid", keyPair.getPublicKey());
                    fail(algorithm.getName() + " exports a " + keyAlgorithm.getName() + " key");
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- header and key mismatch

    @Test
    public void tokenWhoseHeaderAlgDiffersFromTheKeysAlgorithmIsRejected() throws Exception {
        Map<SigningAlgorithm, SigningKeyPair> keyPairs = generateOneKeyPairPerAlgorithm();

        // Every ordered pair: a Falcon header with an RSA, EC or Ed25519 key, each of those headers with a Falcon
        // key, and the rest. The signature is a valid one for the key over that very header and payload, so the
        // header's "alg" is the only thing wrong with the token.
        for (SigningAlgorithm headerAlgorithm : SigningAlgorithm.values()) {
            for (SigningAlgorithm keyAlgorithm : SigningAlgorithm.values()) {
                if (headerAlgorithm == keyAlgorithm) {
                    continue;
                }
                SigningKeyPair keyPair = keyPairs.get(keyAlgorithm);
                String jws = createJws(renamed(headerAlgorithm.getJwsAlg(),
                        keyAlgorithm.getJwtAlgorithm(keyPair.getPrivateKey())), "kid");
                assertEquals(headerAlgorithm.getJwsAlg(), header(jws).get("alg").getAsString());
                assertTrue(keyAlgorithm.verify(signingInput(jws), signature(jws), keyPair.getPublicKey()));

                long before = SigningOperationCounters.getLibraryVerificationCount();
                assertFalse("header " + headerAlgorithm.getName() + ", key " + keyAlgorithm.getName(),
                        SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
                // rejected on the header alone
                assertEquals(before, SigningOperationCounters.getLibraryVerificationCount());
            }
        }
    }

    @Test
    public void tokenWithAnotherSpellingOfTheAlgIsRejected() throws Exception {
        Map<SigningAlgorithm, SigningKeyPair> keyPairs = generateOneKeyPairPerAlgorithm();
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = keyPairs.get(algorithm);
            Algorithm jwtAlgorithm = algorithm.getJwtAlgorithm(keyPair.getPrivateKey());
            assertTrue(SigningAlgorithm.verifyJws(createJws(jwtAlgorithm, "kid"), keyPair.getPublicKey()));

            List<String> spellings = new ArrayList<>(List.of(algorithm.getName(), algorithm.getJwsAlg().toLowerCase(),
                    algorithm.getJwsAlg().toUpperCase(), algorithm.getJwsAlg() + " ", "none", ""));
            if (algorithm == SigningAlgorithm.ED25519) {
                spellings.add("EdDSA");
            }
            for (String spelling : spellings) {
                if (spelling.equals(algorithm.getJwsAlg())) {
                    continue;
                }
                String jws = createJws(renamed(spelling, jwtAlgorithm), "kid");
                assertTrue(algorithm.verify(signingInput(jws), signature(jws), keyPair.getPublicKey()));
                assertFalse("alg " + spelling + " with a " + algorithm.getName() + " key",
                        SigningAlgorithm.verifyJws(jws, keyPair.getPublicKey()));
            }
        }
    }

    @Test
    public void malformedTokensAreRejected() throws Exception {
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            SigningKeyPair keyPair = algorithm.generateKeyPair();
            SigningPublicKey publicKey = keyPair.getPublicKey();
            String jws = createJws(keyPair, "kid");
            String[] parts = jws.split("\\.");
            assertTrue(SigningAlgorithm.verifyJws(jws, publicKey));

            assertFalse(SigningAlgorithm.verifyJws(null, publicKey));
            assertFalse(SigningAlgorithm.verifyJws(jws, null));
            assertFalse(SigningAlgorithm.verifyJws("", publicKey));
            assertFalse(SigningAlgorithm.verifyJws(parts[0] + "." + parts[1], publicKey));
            assertFalse(SigningAlgorithm.verifyJws(parts[0] + "." + parts[1] + ".", publicKey));
            assertFalse(SigningAlgorithm.verifyJws(jws + ".", publicKey));
            assertFalse(SigningAlgorithm.verifyJws(jws + "." + parts[2], publicKey));
            assertFalse(SigningAlgorithm.verifyJws("." + parts[1] + "." + parts[2], publicKey));
            assertFalse(SigningAlgorithm.verifyJws("!!!." + parts[1] + "." + parts[2], publicKey));
            assertFalse(SigningAlgorithm.verifyJws(parts[0] + "." + parts[1] + ".!!!", publicKey));

            // headers that are not a JSON object with a string "alg"
            for (String header : new String[]{"not json", "[]", "\"" + algorithm.getJwsAlg() + "\"", "{}",
                    "{\"alg\":null}", "{\"alg\":256}", "{\"alg\":[\"" + algorithm.getJwsAlg() + "\"]}",
                    "{\"alg\":{\"alg\":\"" + algorithm.getJwsAlg() + "\"}}", "{\"ALG\":\"" + algorithm.getJwsAlg()
                    + "\"}"}) {
                String encodedHeader = Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(header.getBytes(StandardCharsets.UTF_8));
                // signed with the key, so that only the header can be the reason
                byte[] input = (encodedHeader + "." + parts[1]).getBytes(StandardCharsets.UTF_8);
                byte[] signature = algorithm.getJwtAlgorithm(keyPair.getPrivateKey()).sign(input);
                assertTrue(algorithm.verify(input, signature, publicKey));
                assertFalse("header " + header, SigningAlgorithm.verifyJws(
                        encodedHeader + "." + parts[1] + "."
                                + Base64.getUrlEncoder().withoutPadding().encodeToString(signature), publicKey));
            }
        }
    }

    // ---------------------------------------------------------------- RS256 is unchanged

    @Test
    public void rs256SignatureIsByteIdenticalToTodays() throws Exception {
        // PKCS#1 v1.5 is deterministic, so the two code paths must produce the same bytes for the same key
        Utils.PubPriKey rsa = Utils.generateNewPubPriKey();
        SigningKeyPair keyPair = SigningAlgorithm.RS256.parseKeyPair(rsa.toString());
        assertEquals(rsa.publicKey, keyPair.getPublicKey().getEncoded());
        assertEquals(rsa.privateKey, keyPair.getPrivateKey().getEncoded());
        assertEquals(rsa.toString(), keyPair.toStoredString());

        String jws = createJws(keyPair, "kid");
        String signingInput = jws.substring(0, jws.lastIndexOf('.'));
        String todays = Utils.signWithPrivateKey(signingInput, rsa.privateKey, true);
        assertArrayEquals(Base64.getUrlDecoder().decode(todays), signature(jws));
        assertEquals(256, signature(jws).length);

        // and today's java-jwt call
        KeyFactory factory = KeyFactory.getInstance("RSA");
        Algorithm todaysAlgorithm = Algorithm.RSA256(
                (RSAPublicKey) factory.generatePublic(
                        new X509EncodedKeySpec(Base64.getDecoder().decode(rsa.publicKey))),
                (java.security.interfaces.RSAPrivateKey) factory.generatePrivate(
                        new PKCS8EncodedKeySpec(Base64.getDecoder().decode(rsa.privateKey))));
        assertEquals(createJws(todaysAlgorithm, "kid"), jws);

        // each side accepts what the other signed
        assertTrue(Utils.verifyWithPublicKey(signingInput, jws.substring(jws.lastIndexOf('.') + 1), rsa.publicKey,
                true));
        assertTrue(SigningAlgorithm.RS256.verify(signingInput.getBytes(StandardCharsets.UTF_8),
                Base64.getUrlDecoder().decode(todays), keyPair.getPublicKey()));
        // today's legacy tokens carry a padded signature; the token-level check still reads it
        assertTrue(todays.endsWith("="));
        assertTrue(SigningAlgorithm.verifyJws(signingInput + "." + todays, keyPair.getPublicKey()));
    }

    // ---------------------------------------------------------------- helpers

    static Map<SigningAlgorithm, SigningKeyPair> generateOneKeyPairPerAlgorithm() {
        Map<SigningAlgorithm, SigningKeyPair> keyPairs = new EnumMap<>(SigningAlgorithm.class);
        for (SigningAlgorithm algorithm : SigningAlgorithm.values()) {
            keyPairs.put(algorithm, algorithm.generateKeyPair());
        }
        return keyPairs;
    }

    /**
     * A java-jwt algorithm that signs like the given one but writes another "alg" into the header.
     */
    static Algorithm renamed(String name, Algorithm delegate) {
        return new Algorithm(name, "test") {
            @Override
            public void verify(DecodedJWT jwt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public byte[] sign(byte[] headerBytes, byte[] payloadBytes) {
                return delegate.sign(headerBytes, payloadBytes);
            }

            @Override
            public byte[] sign(byte[] contentBytes) {
                return delegate.sign(contentBytes);
            }
        };
    }

    private static void assertSignatureFraming(SigningAlgorithm algorithm, byte[] signature) {
        switch (algorithm) {
            case RS256:
                assertEquals(256, signature.length);
                break;
            case ES256:
            case ED25519:
                assertEquals(64, signature.length);
                break;
            case FALCON_R3:
                assertTrue(signature.length >= 617 && signature.length <= 689);
                assertEquals(0x39, signature[0]);
                break;
            default:
                fail();
        }
    }

    /**
     * The X.509 encoding of a P-256 public key with the point (x, y), whether or not that is a point of the curve:
     * the encoding of a generated key, which ends with the 32 bytes of x and the 32 bytes of y, with those replaced.
     */
    private static String p256PublicKey(ECPublicKey generated, BigInteger x, BigInteger y) {
        byte[] encoded = generated.getEncoded();
        assertEquals(91, encoded.length);
        // 0x04: an uncompressed point
        assertEquals(0x04, encoded[26]);
        System.arraycopy(unsigned32Bytes(x), 0, encoded, 27, 32);
        System.arraycopy(unsigned32Bytes(y), 0, encoded, 59, 32);
        return base64(encoded);
    }

    /**
     * The PKCS#8 encoding of a P-256 private key with the value s, whether or not s is in the allowed range. The
     * optional public key is left out.
     */
    private static String p256PrivateKey(BigInteger s) {
        byte[] prefix = SigningTestHelper.hex(
                // PrivateKeyInfo: version 0, id-ecPublicKey with prime256v1
                "3041020100" + "301306072a8648ce3d020106082a8648ce3d030107"
                        // an OCTET STRING with the ECPrivateKey of RFC 5915: version 1, and the 32 bytes of s
                        + "0427" + "3025020101" + "0420");
        byte[] encoded = Arrays.copyOf(prefix, prefix.length + 32);
        System.arraycopy(unsigned32Bytes(s), 0, encoded, prefix.length, 32);
        return base64(encoded);
    }

    private static byte[] unsigned32Bytes(BigInteger value) {
        assertTrue(value.signum() >= 0 && value.bitLength() <= 256);
        byte[] bytes = value.toByteArray();
        byte[] result = new byte[32];
        int length = Math.min(bytes.length, 32);
        // toByteArray may have a leading zero byte, for the sign
        System.arraycopy(bytes, bytes.length - length, result, 32 - length, length);
        return result;
    }

    private static void assertKeyRejected(SigningAlgorithm algorithm, KeyPair keyPair) {
        assertParseKeyPairFails(algorithm, SigningTestHelper.toStoredString(keyPair));
        assertParsePublicKeyFails(algorithm, base64(keyPair.getPublic().getEncoded()));
        assertParsePrivateKeyFails(algorithm, base64(keyPair.getPrivate().getEncoded()));
    }

    private static void assertParseKeyPairFails(SigningAlgorithm algorithm, String stored) {
        try {
            algorithm.parseKeyPair(stored);
            fail(algorithm.getName() + " parsed a key pair it must reject");
        } catch (InvalidKeySpecException ignored) {
        }
    }

    private static void assertParsePublicKeyFails(SigningAlgorithm algorithm, String encoded) {
        try {
            algorithm.parsePublicKey(encoded);
            fail(algorithm.getName() + " parsed a public key it must reject");
        } catch (InvalidKeySpecException ignored) {
        }
    }

    private static void assertParsePrivateKeyFails(SigningAlgorithm algorithm, String encoded) {
        try {
            algorithm.parsePrivateKey(encoded);
            fail(algorithm.getName() + " parsed a private key it must reject");
        } catch (InvalidKeySpecException ignored) {
        }
    }
}

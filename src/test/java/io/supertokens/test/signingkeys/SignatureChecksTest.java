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

import io.supertokens.signingkeys.algorithms.SignatureChecks;
import io.supertokens.signingkeys.algorithms.SigningAlgorithm;
import io.supertokens.signingkeys.algorithms.SigningKeyPair;
import io.supertokens.signingkeys.algorithms.SigningPublicKey;
import org.junit.Test;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

import static io.supertokens.test.signingkeys.SigningTestHelper.assertRejectedBeforeLibrary;
import static io.supertokens.test.signingkeys.SigningTestHelper.assertRejectedByLibrary;
import static io.supertokens.test.signingkeys.SigningTestHelper.createJws;
import static io.supertokens.test.signingkeys.SigningTestHelper.signature;
import static io.supertokens.test.signingkeys.SigningTestHelper.signingInput;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * The signatures and keys that {@link SigningAlgorithm#verify} must turn down by its own checks, without the JDK or
 * Bouncy Castle ever seeing them.
 */
public class SignatureChecksTest {
    private static final BigInteger N = SignatureChecks.P256_ORDER;
    private static final BigInteger L = SignatureChecks.ED25519_ORDER;

    // ---------------------------------------------------------------- ES256

    @Test
    public void es256SignaturesOutsideTheValidRangeNeverReachTheJdk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
        SigningPublicKey publicKey = keyPair.getPublicKey();
        String jws = createJws(keyPair, "kid");
        byte[] input = signingInput(jws);
        byte[] valid = signature(jws);
        byte[] validR = Arrays.copyOfRange(valid, 0, 32);
        byte[] validS = Arrays.copyOfRange(valid, 32, 64);
        assertTrue(SigningAlgorithm.ES256.verify(input, valid, publicKey));

        // the signature of CVE-2022-21449
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, new byte[64], publicKey);

        byte[] zero = new byte[32];
        byte[] n = to32Bytes(N);
        byte[] nPlusOne = to32Bytes(N.add(BigInteger.ONE));
        byte[] max = new byte[32];
        Arrays.fill(max, (byte) 0xFF);

        // r = 0, s = 0
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(zero, validS), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(validR, zero), publicKey);
        // r = n, s = n
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(n, validS), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(validR, n), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(n, n), publicKey);
        // r > n, s > n
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(nPlusOne, validS), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(max, validS), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(validR, nPlusOne), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, concat(validR, max), publicKey);

        // the largest values still in range pass the checks; it is the JDK that finds the signature wrong
        byte[] nMinusOne = to32Bytes(N.subtract(BigInteger.ONE));
        byte[] one = to32Bytes(BigInteger.ONE);
        assertTrue(SignatureChecks.es256(jcaPublicKey("EC", publicKey), concat(nMinusOne, validS)));
        assertTrue(SignatureChecks.es256(jcaPublicKey("EC", publicKey), concat(one, one)));
        assertRejectedByLibrary(SigningAlgorithm.ES256, input, concat(nMinusOne, validS), publicKey);
        assertRejectedByLibrary(SigningAlgorithm.ES256, input, concat(validR, nMinusOne), publicKey);
        assertRejectedByLibrary(SigningAlgorithm.ES256, input, concat(one, one), publicKey);
    }

    @Test
    public void es256SignaturesOfAnotherLengthNeverReachTheJdk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ES256.generateKeyPair();
        SigningPublicKey publicKey = keyPair.getPublicKey();
        String jws = createJws(keyPair, "kid");
        byte[] input = signingInput(jws);
        byte[] valid = signature(jws);
        assertEquals(64, valid.length);

        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, Arrays.copyOf(valid, 63), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, Arrays.copyOf(valid, 65), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, Arrays.copyOfRange(valid, 1, 64), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, new byte[0], publicKey);

        // A DER signature by the same key over the same input. It is a valid signature, and the JDK says so, but
        // it is not what a JWS carries.
        PrivateKey jcaPrivateKey = KeyFactory.getInstance("EC").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyPair.getPrivateKey().getEncoded())));
        byte[] der = null;
        for (int i = 0; i < 100 && (der == null || der.length < 70 || der.length > 72); i++) {
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(jcaPrivateKey);
            signer.update(input);
            der = signer.sign();
        }
        assertTrue(der.length >= 70 && der.length <= 72);
        assertEquals(0x30, der[0]);
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(jcaPublicKey("EC", publicKey));
        verifier.update(input);
        assertTrue(verifier.verify(der));

        assertRejectedBeforeLibrary(SigningAlgorithm.ES256, input, der, publicKey);
        assertFalse(SignatureChecks.es256(jcaPublicKey("EC", publicKey), der));
    }

    @Test
    public void es256KeyOnAnotherCurveNeverReachesTheJdk() throws Exception {
        // A key on another curve can't become an ES256 key (parsing rejects it, see SigningAlgorithmTest), and the
        // check that runs before every verification turns it down as well.
        for (String curve : new String[]{"secp384r1", "secp521r1"}) {
            KeyPair keyPair = SigningTestHelper.generateEcKeyPair(curve);
            Signature signer = Signature.getInstance("SHA256withECDSAinP1363Format");
            signer.initSign(keyPair.getPrivate());
            signer.update(new byte[]{1, 2, 3});
            byte[] wrongCurveSignature = signer.sign();
            assertNotEquals(64, wrongCurveSignature.length);

            assertFalse(SignatureChecks.isP256Key(keyPair.getPublic()));
            assertFalse(SignatureChecks.isP256Key(keyPair.getPrivate()));
            assertFalse(SignatureChecks.es256(keyPair.getPublic(), wrongCurveSignature));
            // even with a signature that has the framing of a P-256 one
            byte[] framed = new byte[64];
            framed[31] = 1;
            framed[63] = 1;
            assertFalse(SignatureChecks.es256(keyPair.getPublic(), framed));
        }

        KeyPair p256 = SigningTestHelper.generateEcKeyPair("secp256r1");
        byte[] framed = new byte[64];
        framed[31] = 1;
        framed[63] = 1;
        assertTrue(SignatureChecks.isP256Key(p256.getPublic()));
        assertTrue(SignatureChecks.isP256Key(p256.getPrivate()));
        assertTrue(SignatureChecks.es256(p256.getPublic(), framed));

        // keys that are no EC keys at all
        assertFalse(SignatureChecks.es256(SigningTestHelper.generateJcaKeyPair("RSA").getPublic(), framed));
        assertFalse(SignatureChecks.es256(SigningTestHelper.generateJcaKeyPair("Ed25519").getPublic(), framed));
        assertFalse(SignatureChecks.es256(null, framed));
        assertFalse(SignatureChecks.es256(p256.getPublic(), null));
    }

    // ---------------------------------------------------------------- Ed25519

    @Test
    public void ed25519SignatureWithSNotBelowTheGroupOrderNeverReachesTheJdk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ED25519.generateKeyPair();
        SigningPublicKey publicKey = keyPair.getPublicKey();
        String jws = createJws(keyPair, "kid");
        byte[] input = signingInput(jws);
        byte[] valid = signature(jws);
        assertEquals(64, valid.length);
        assertTrue(SigningAlgorithm.ED25519.verify(input, valid, publicKey));

        // S -> S + L: the same signature to a verifier that reduces S, which is why it must not be accepted
        BigInteger s = fromLittleEndian(Arrays.copyOfRange(valid, 32, 64));
        assertTrue(s.compareTo(L) < 0);
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, withS(valid, s.add(L)), publicKey);

        // S = L, and the largest S that fits
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, withS(valid, L), publicKey);
        byte[] maxS = valid.clone();
        Arrays.fill(maxS, 32, 64, (byte) 0xFF);
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, maxS, publicKey);

        // S = L - 1 passes the check; it is the JDK that finds the signature wrong
        byte[] justBelowL = withS(valid, L.subtract(BigInteger.ONE));
        assertTrue(SignatureChecks.ed25519(jcaPublicKey("Ed25519", publicKey), justBelowL));
        assertRejectedByLibrary(SigningAlgorithm.ED25519, input, justBelowL, publicKey);
    }

    @Test
    public void ed25519SignaturesOfAnotherLengthNeverReachTheJdk() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.ED25519.generateKeyPair();
        SigningPublicKey publicKey = keyPair.getPublicKey();
        String jws = createJws(keyPair, "kid");
        byte[] input = signingInput(jws);
        byte[] valid = signature(jws);

        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, Arrays.copyOf(valid, 63), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, Arrays.copyOf(valid, 65), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, Arrays.copyOfRange(valid, 1, 64), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.ED25519, input, new byte[0], publicKey);
    }

    @Test
    public void ed25519KeyOfAnotherTypeNeverReachesTheJdk() throws Exception {
        byte[] framed = new byte[64];

        KeyPair ed25519 = SigningTestHelper.generateJcaKeyPair("Ed25519");
        assertTrue(SignatureChecks.isEd25519Key(ed25519.getPublic()));
        assertTrue(SignatureChecks.isEd25519Key(ed25519.getPrivate()));
        assertTrue(SignatureChecks.ed25519(ed25519.getPublic(), framed));

        for (KeyPair other : new KeyPair[]{SigningTestHelper.generateJcaKeyPair("Ed448"),
                SigningTestHelper.generateJcaKeyPair("X25519"), SigningTestHelper.generateJcaKeyPair("RSA"),
                SigningTestHelper.generateEcKeyPair("secp256r1")}) {
            assertFalse(SignatureChecks.isEd25519Key(other.getPublic()));
            assertFalse(SignatureChecks.isEd25519Key(other.getPrivate()));
            assertFalse(SignatureChecks.ed25519(other.getPublic(), framed));
        }
        assertFalse(SignatureChecks.ed25519(null, framed));
        assertFalse(SignatureChecks.ed25519(ed25519.getPublic(), null));
    }

    // ---------------------------------------------------------------- Falcon-R3

    @Test
    public void falconSignaturesWithTheWrongFramingNeverReachBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        SigningPublicKey publicKey = keyPair.getPublicKey();
        String jws = createJws(keyPair, "kid");
        byte[] input = signingInput(jws);
        byte[] valid = signature(jws);
        assertTrue(valid.length >= 617 && valid.length <= 689);
        assertEquals(0x39, valid[0]);
        assertTrue(SigningAlgorithm.FALCON_R3.verify(input, valid, publicKey));

        // too short, too long
        assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, 616), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, 690), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, 41), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, Arrays.copyOf(valid, 1), publicKey);
        assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, new byte[0], publicKey);
        // the padded format of Falcon-512 is 666 bytes with the header 0x39 as well, but a compressed signature that
        // happens to be padded with zero bytes is one that Bouncy Castle rejects (see FalconR3Test)

        // 0x3A is Falcon-1024, 0x29 is how the signature inside a NIST signed message starts, 0x59 is the constant-time
        // format (and the private key header)
        for (byte header : new byte[]{0x3A, 0x29, 0x59, 0x49, 0x38, 0x00, 0x09}) {
            byte[] changed = valid.clone();
            changed[0] = header;
            assertRejectedBeforeLibrary(SigningAlgorithm.FALCON_R3, input, changed, publicKey);
        }

        // the shortest and the longest that pass the checks; it is Bouncy Castle that finds them wrong
        byte[] shortest = Arrays.copyOf(valid, 617);
        byte[] longest = Arrays.copyOf(valid, 689);
        assertTrue(SignatureChecks.falconR3(Base64.getDecoder().decode(publicKey.getEncoded()), shortest));
        assertTrue(SignatureChecks.falconR3(Base64.getDecoder().decode(publicKey.getEncoded()), longest));
        if (valid.length != 617) {
            assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, shortest, publicKey);
        }
        if (valid.length != 689) {
            assertRejectedByLibrary(SigningAlgorithm.FALCON_R3, input, longest, publicKey);
        }
    }

    @Test
    public void falcon1024KeyNeverReachesBouncyCastle() throws Exception {
        SigningKeyPair keyPair = SigningAlgorithm.FALCON_R3.generateKeyPair();
        byte[] publicKey = Base64.getDecoder().decode(keyPair.getPublicKey().getEncoded());
        byte[] valid = signature(createJws(keyPair, "kid"));
        assertTrue(SignatureChecks.isFalconR3PublicKey(publicKey));
        assertTrue(SignatureChecks.falconR3(publicKey, valid));

        // A Falcon-1024 key can't become a Falcon-R3 key (parsing rejects it, see SigningAlgorithmTest), and the
        // check that runs before every verification turns it down as well.
        byte[] falcon1024 = SigningTestHelper.generateFalcon1024KeyPair()[0];
        assertEquals(1793, falcon1024.length);
        assertEquals(0x0A, falcon1024[0]);
        assertFalse(SignatureChecks.isFalconR3PublicKey(falcon1024));
        assertFalse(SignatureChecks.falconR3(falcon1024, valid));

        // its header on a key of the right length, and the right header on its length
        byte[] changedHeader = publicKey.clone();
        changedHeader[0] = 0x0A;
        assertFalse(SignatureChecks.falconR3(changedHeader, valid));
        byte[] changedLength = falcon1024.clone();
        changedLength[0] = 0x09;
        assertFalse(SignatureChecks.falconR3(changedLength, valid));

        // truncated, too long, missing
        assertFalse(SignatureChecks.falconR3(Arrays.copyOf(publicKey, 896), valid));
        assertFalse(SignatureChecks.falconR3(Arrays.copyOf(publicKey, 898), valid));
        assertFalse(SignatureChecks.falconR3(new byte[0], valid));
        assertFalse(SignatureChecks.falconR3(null, valid));
        assertFalse(SignatureChecks.falconR3(publicKey, null));
    }

    // ---------------------------------------------------------------- helpers

    private static PublicKey jcaPublicKey(String keyFactory, SigningPublicKey publicKey) throws Exception {
        return KeyFactory.getInstance(keyFactory).generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey.getEncoded())));
    }

    private static byte[] to32Bytes(BigInteger value) {
        byte[] bytes = value.toByteArray();
        byte[] result = new byte[32];
        int length = Math.min(bytes.length, 32);
        System.arraycopy(bytes, bytes.length - length, result, 32 - length, length);
        return result;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static BigInteger fromLittleEndian(byte[] littleEndian) {
        byte[] bigEndian = new byte[littleEndian.length];
        for (int i = 0; i < littleEndian.length; i++) {
            bigEndian[i] = littleEndian[littleEndian.length - 1 - i];
        }
        return new BigInteger(1, bigEndian);
    }

    private static byte[] withS(byte[] signature, BigInteger s) {
        byte[] bigEndian = to32Bytes(s);
        byte[] result = signature.clone();
        for (int i = 0; i < 32; i++) {
            result[32 + i] = bigEndian[31 - i];
        }
        return result;
    }
}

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
package io.supertokens.signingkeys.algorithms;

import com.auth0.jwt.algorithms.Algorithm;
import com.google.gson.JsonObject;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.pqc.crypto.falcon.FalconKeyGenerationParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconKeyPairGenerator;
import org.bouncycastle.pqc.crypto.falcon.FalconParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconPrivateKeyParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconPublicKeyParameters;
import org.bouncycastle.pqc.crypto.falcon.FalconSigner;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import java.util.Base64;

/**
 * Falcon-512 as submitted to round 3 of the NIST competition, with Bouncy Castle's lightweight API. No JCA provider is
 * registered.
 *
 * <p>
 * Keys are stored in the round-3 encodings, which are also those of the NIST known-answer vectors:
 * </p>
 * <ul>
 * <li>public: 897 bytes, the header byte 0x09 (0x00 + logn) and the 896 bytes of h</li>
 * <li>private: 1281 bytes, the header byte 0x59 (0x50 + logn) and then f (384 bytes), g (384 bytes) and F (512
 * bytes)</li>
 * </ul>
 * <p>
 * A signature is the header byte 0x39 (0x30 + logn), a 40-byte nonce and the compressed body, 617 to 689 bytes in all.
 * </p>
 */
final class FalconR3Primitives extends AlgorithmPrimitives {
    private static final FalconParameters PARAMETERS = FalconParameters.falcon_512;

    private static final int PRIVATE_KEY_LENGTH = 1281;
    private static final byte PRIVATE_KEY_HEADER = 0x59;
    private static final int SMALL_F_LENGTH = 384;
    private static final int SMALL_G_LENGTH = 384;
    private static final int BIG_F_LENGTH = 512;

    private static final byte[] PAIR_CHECK_MESSAGE = "supertokens falcon-512-round3 pair check"
            .getBytes(StandardCharsets.US_ASCII);

    // SecureRandom is thread-safe
    private static final SecureRandom RANDOM = new SecureRandom();

    @Override
    SigningKeyPair generateKeyPair() {
        FalconKeyPairGenerator generator = new FalconKeyPairGenerator();
        generator.init(new FalconKeyGenerationParameters(RANDOM, PARAMETERS));
        AsymmetricCipherKeyPair keyPair = generator.generateKeyPair();
        FalconPublicKeyParameters publicKey = (FalconPublicKeyParameters) keyPair.getPublic();
        FalconPrivateKeyParameters privateKey = (FalconPrivateKeyParameters) keyPair.getPrivate();

        // Bouncy Castle keeps both keys without their header byte
        byte[] publicEncoding = withHeader(SignatureChecks.FALCON_R3_PUBLIC_KEY_HEADER, publicKey.getH());
        byte[] privateEncoding = withHeader(PRIVATE_KEY_HEADER, privateKey.getEncoded());
        if (!SignatureChecks.isFalconR3PublicKey(publicEncoding) || privateEncoding.length != PRIVATE_KEY_LENGTH) {
            throw new IllegalStateException("Unexpected Falcon-512 key encoding");
        }

        Base64.Encoder encoder = Base64.getEncoder();
        return new SigningKeyPair(
                new SigningPublicKey(SigningAlgorithm.FALCON_R3, encoder.encodeToString(publicEncoding),
                        publicEncoding, publicKey),
                new SigningPrivateKey(SigningAlgorithm.FALCON_R3, encoder.encodeToString(privateEncoding),
                        privateKey));
    }

    @Override
    SigningPublicKey parsePublicKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        // the length and the header byte tell Falcon-512 from Falcon-1024 (1793 bytes starting 0x0A)
        if (!SignatureChecks.isFalconR3PublicKey(decoded)) {
            throw new InvalidKeySpecException("Not a round-3 Falcon-512 public key");
        }
        try {
            return new SigningPublicKey(SigningAlgorithm.FALCON_R3, encoded, decoded,
                    new FalconPublicKeyParameters(PARAMETERS, Arrays.copyOfRange(decoded, 1, decoded.length)));
        } catch (RuntimeException e) {
            throw new InvalidKeySpecException("Not a round-3 Falcon-512 public key");
        }
    }

    /**
     * Only takes the encoding apart. It runs no Falcon arithmetic and signs nothing, so it can't tell whether the key
     * belongs to a public key: {@link #keyPairMatches} does that.
     */
    @Override
    SigningPrivateKey parsePrivateKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        if (decoded.length != PRIVATE_KEY_LENGTH || decoded[0] != PRIVATE_KEY_HEADER) {
            throw new InvalidKeySpecException("Not a round-3 Falcon-512 private key");
        }
        int gOffset = 1 + SMALL_F_LENGTH;
        int bigFOffset = gOffset + SMALL_G_LENGTH;
        try {
            // the last argument is the public key, which signing does not need
            return new SigningPrivateKey(SigningAlgorithm.FALCON_R3, encoded,
                    new FalconPrivateKeyParameters(PARAMETERS,
                            Arrays.copyOfRange(decoded, 1, gOffset),
                            Arrays.copyOfRange(decoded, gOffset, bigFOffset),
                            Arrays.copyOfRange(decoded, bigFOffset, bigFOffset + BIG_F_LENGTH),
                            new byte[0]));
        } catch (RuntimeException e) {
            throw new InvalidKeySpecException("Not a round-3 Falcon-512 private key");
        }
    }

    @Override
    Algorithm jwtAlgorithm(SigningPrivateKey privateKey) {
        return new FalconR3JwtAlgorithm(privateKey.getFalconKey());
    }

    @Override
    boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey) {
        if (!SignatureChecks.falconR3(publicKey.getFalconEncoding(), signature)) {
            return false;
        }
        SigningOperationCounters.countLibraryVerification();
        try {
            // Bouncy Castle decodes the compressed body, and rejects one that is not in its one canonical form
            FalconSigner verifier = new FalconSigner();
            verifier.init(false, publicKey.getFalconKey());
            return verifier.verifySignature(signingInput, signature);
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    JsonObject toJwk(String kid, SigningPublicKey publicKey) {
        JsonObject jwk = new JsonObject();
        jwk.addProperty("kty", "AKP");
        jwk.addProperty("kid", kid);
        // the public key as it is stored, header byte included
        jwk.addProperty("pub", base64Url(publicKey.getFalconEncoding()));
        jwk.addProperty("alg", SigningAlgorithm.FALCON_R3.getJwsAlg());
        jwk.addProperty("use", "sig");
        return jwk;
    }

    /**
     * One Falcon signature: 0x39, the nonce, the compressed body.
     */
    static byte[] sign(FalconPrivateKeyParameters privateKey, byte[] message) {
        SigningOperationCounters.countFalconSignature();
        // a FalconSigner is not thread-safe, and cheap to make
        FalconSigner signer = new FalconSigner();
        signer.init(true, new ParametersWithRandom(privateKey, RANDOM));
        try {
            return signer.generateSignature(message);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The pair check: one signature with the private half, verified with the public half.
     */
    static boolean keyPairMatches(SigningKeyPair keyPair) {
        try {
            byte[] signature = sign(keyPair.getPrivateKey().getFalconKey(), PAIR_CHECK_MESSAGE);
            return SigningAlgorithm.FALCON_R3.verify(PAIR_CHECK_MESSAGE, signature, keyPair.getPublicKey());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static byte[] withHeader(byte header, byte[] rest) {
        byte[] result = new byte[rest.length + 1];
        result[0] = header;
        System.arraycopy(rest, 0, result, 1, rest.length);
        return result;
    }
}

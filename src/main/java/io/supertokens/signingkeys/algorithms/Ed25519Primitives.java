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

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Ed25519 (RFC 8032), with the JDK's implementation. Keys of any other type, Ed448 included, are rejected.
 */
final class Ed25519Primitives extends AlgorithmPrimitives {
    // an Ed25519 SubjectPublicKeyInfo is 12 bytes of DER and then the 32-byte public key of RFC 8032
    private static final int SPKI_LENGTH = 44;
    private static final int PUBLIC_KEY_LENGTH = 32;

    @Override
    SigningKeyPair generateKeyPair() {
        try {
            KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            Base64.Encoder encoder = Base64.getEncoder();
            return new SigningKeyPair(
                    new SigningPublicKey(SigningAlgorithm.ED25519,
                            encoder.encodeToString(keyPair.getPublic().getEncoded()), keyPair.getPublic()),
                    new SigningPrivateKey(SigningAlgorithm.ED25519,
                            encoder.encodeToString(keyPair.getPrivate().getEncoded()), keyPair.getPrivate()));
        } catch (GeneralSecurityException e) {
            // every JDK since 15 has Ed25519
            throw new IllegalStateException(e);
        }
    }

    @Override
    SigningPublicKey parsePublicKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PublicKey publicKey = keyFactory().generatePublic(new X509EncodedKeySpec(decoded));
        if (!SignatureChecks.isEd25519Key(publicKey) || publicKey.getEncoded() == null
                || publicKey.getEncoded().length != SPKI_LENGTH) {
            throw new InvalidKeySpecException("Not an Ed25519 public key");
        }
        return new SigningPublicKey(SigningAlgorithm.ED25519, encoded, publicKey);
    }

    @Override
    SigningPrivateKey parsePrivateKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PrivateKey privateKey = keyFactory().generatePrivate(new PKCS8EncodedKeySpec(decoded));
        if (!SignatureChecks.isEd25519Key(privateKey)) {
            throw new InvalidKeySpecException("Not an Ed25519 private key");
        }
        return new SigningPrivateKey(SigningAlgorithm.ED25519, encoded, privateKey);
    }

    @Override
    Algorithm jwtAlgorithm(SigningPrivateKey privateKey) {
        return new Ed25519JwtAlgorithm(privateKey.getJcaKey());
    }

    @Override
    boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey) {
        if (!SignatureChecks.ed25519(publicKey.getJcaKey(), signature)) {
            return false;
        }
        SigningOperationCounters.countLibraryVerification();
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey.getJcaKey());
            verifier.update(signingInput);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    @Override
    JsonObject toJwk(String kid, SigningPublicKey publicKey) {
        // The JDK's own encoding of the key, not the stored bytes: it is always the 44-byte form.
        byte[] spki = publicKey.getJcaKey().getEncoded();
        JsonObject jwk = new JsonObject();
        jwk.addProperty("kty", "OKP");
        jwk.addProperty("kid", kid);
        jwk.addProperty("crv", "Ed25519");
        // RFC 8037 section 2: the public key as RFC 8032 encodes it, which is the last 32 bytes
        jwk.addProperty("x", base64Url(Arrays.copyOfRange(spki, SPKI_LENGTH - PUBLIC_KEY_LENGTH, SPKI_LENGTH)));
        jwk.addProperty("alg", SigningAlgorithm.ED25519.getJwsAlg());
        jwk.addProperty("use", "sig");
        return jwk;
    }

    private static KeyFactory keyFactory() {
        try {
            return KeyFactory.getInstance("Ed25519");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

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
import io.supertokens.utils.Utils;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * RS256, with the keys, the signature and the JWK the core has always had.
 */
final class Rs256Primitives extends AlgorithmPrimitives {

    @Override
    SigningKeyPair generateKeyPair() {
        try {
            // the generator every RSA key of the core comes from: RSA 2048, e = 65537
            Utils.PubPriKey generated = Utils.generateNewPubPriKey();
            return SigningAlgorithm.RS256.parseKeyPair(generated.toString());
        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            // every JDK has RSA, and the key was just generated
            throw new IllegalStateException(e);
        }
    }

    @Override
    SigningPublicKey parsePublicKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PublicKey publicKey = keyFactory().generatePublic(new X509EncodedKeySpec(decoded));
        if (!(publicKey instanceof RSAPublicKey)) {
            throw new InvalidKeySpecException("Not an RSA public key");
        }
        return new SigningPublicKey(SigningAlgorithm.RS256, encoded, publicKey);
    }

    @Override
    SigningPrivateKey parsePrivateKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PrivateKey privateKey = keyFactory().generatePrivate(new PKCS8EncodedKeySpec(decoded));
        if (!(privateKey instanceof RSAPrivateKey)) {
            throw new InvalidKeySpecException("Not an RSA private key");
        }
        return new SigningPrivateKey(SigningAlgorithm.RS256, encoded, privateKey);
    }

    @Override
    String storedHalvesSeparator() {
        // Old dynamic keys were stored with ";" between the halves, see Utils.PubPriKey. Neither character is in
        // the base64 alphabet.
        return "[|;]";
    }

    @Override
    Algorithm jwtAlgorithm(SigningPrivateKey privateKey) {
        return Algorithm.RSA256(null, (RSAPrivateKey) privateKey.getJcaKey());
    }

    @Override
    boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey) {
        SigningOperationCounters.countLibraryVerification();
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey.getJcaKey());
            verifier.update(signingInput);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    @Override
    JsonObject toJwk(String kid, SigningPublicKey publicKey) {
        RSAPublicKey rsaPublicKey = (RSAPublicKey) publicKey.getJcaKey();
        // the members, their order and their encoding are those of SigningKeys.getJWKS
        JsonObject jwk = new JsonObject();
        jwk.addProperty("kty", "RSA");
        jwk.addProperty("kid", kid);
        jwk.addProperty("n", base64Url(unsignedBytes(rsaPublicKey.getModulus())));
        jwk.addProperty("e", base64Url(unsignedBytes(rsaPublicKey.getPublicExponent())));
        jwk.addProperty("alg", SigningAlgorithm.RS256.getJwsAlg());
        jwk.addProperty("use", "sig");
        return jwk;
    }

    private static KeyFactory keyFactory() {
        try {
            return KeyFactory.getInstance("RSA");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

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

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * ES256: ECDSA with SHA-256 on P-256. Keys of any other curve are rejected, and a signature is always the raw
 * 64-byte R || S of RFC 7518 section 3.4, never DER.
 */
final class Es256Primitives extends AlgorithmPrimitives {
    private static final int COORDINATE_LENGTH = 32;

    @Override
    SigningKeyPair generateKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keyPair = generator.generateKeyPair();
            Base64.Encoder encoder = Base64.getEncoder();
            return new SigningKeyPair(
                    new SigningPublicKey(SigningAlgorithm.ES256,
                            encoder.encodeToString(keyPair.getPublic().getEncoded()), keyPair.getPublic()),
                    new SigningPrivateKey(SigningAlgorithm.ES256,
                            encoder.encodeToString(keyPair.getPrivate().getEncoded()), keyPair.getPrivate()));
        } catch (GeneralSecurityException e) {
            // every JDK has P-256
            throw new IllegalStateException(e);
        }
    }

    @Override
    SigningPublicKey parsePublicKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PublicKey publicKey = keyFactory().generatePublic(new X509EncodedKeySpec(decoded));
        if (!(publicKey instanceof ECPublicKey) || !SignatureChecks.isP256Key(publicKey)) {
            throw new InvalidKeySpecException("Not a P-256 public key");
        }
        if (!isOnCurve(((ECPublicKey) publicKey).getW(), ((ECPublicKey) publicKey).getParams())) {
            throw new InvalidKeySpecException("The public key is not a point on P-256");
        }
        return new SigningPublicKey(SigningAlgorithm.ES256, encoded, publicKey);
    }

    @Override
    SigningPrivateKey parsePrivateKey(String encoded, byte[] decoded) throws InvalidKeySpecException {
        PrivateKey privateKey = keyFactory().generatePrivate(new PKCS8EncodedKeySpec(decoded));
        if (!(privateKey instanceof ECPrivateKey) || !SignatureChecks.isP256Key(privateKey)) {
            throw new InvalidKeySpecException("Not a P-256 private key");
        }
        BigInteger s = ((ECPrivateKey) privateKey).getS();
        if (s == null || s.signum() <= 0 || s.compareTo(SignatureChecks.P256_ORDER) >= 0) {
            throw new InvalidKeySpecException("The private key is out of range");
        }
        return new SigningPrivateKey(SigningAlgorithm.ES256, encoded, privateKey);
    }

    @Override
    Algorithm jwtAlgorithm(SigningPrivateKey privateKey) {
        // java-jwt converts the JDK's DER signature to R || S
        return Algorithm.ECDSA256(null, (ECPrivateKey) privateKey.getJcaKey());
    }

    @Override
    boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey) {
        if (!SignatureChecks.es256(publicKey.getJcaKey(), signature)) {
            return false;
        }
        SigningOperationCounters.countLibraryVerification();
        try {
            // "inP1363Format": the signature is R || S
            Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(publicKey.getJcaKey());
            verifier.update(signingInput);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    @Override
    JsonObject toJwk(String kid, SigningPublicKey publicKey) {
        ECPoint w = ((ECPublicKey) publicKey.getJcaKey()).getW();
        JsonObject jwk = new JsonObject();
        jwk.addProperty("kty", "EC");
        jwk.addProperty("kid", kid);
        jwk.addProperty("crv", "P-256");
        // RFC 7518 section 6.2.1.2: always the full 32 bytes, leading zeros included
        jwk.addProperty("x", base64Url(unsignedBytes(w.getAffineX(), COORDINATE_LENGTH)));
        jwk.addProperty("y", base64Url(unsignedBytes(w.getAffineY(), COORDINATE_LENGTH)));
        jwk.addProperty("alg", SigningAlgorithm.ES256.getJwsAlg());
        jwk.addProperty("use", "sig");
        return jwk;
    }

    /**
     * Whether the point satisfies y^2 = x^3 + ax + b (mod p). The JDK does not check this when it decodes a key.
     */
    private static boolean isOnCurve(ECPoint point, ECParameterSpec params) {
        if (point == null || ECPoint.POINT_INFINITY.equals(point)) {
            return false;
        }
        EllipticCurve curve = params.getCurve();
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        BigInteger x = point.getAffineX();
        BigInteger y = point.getAffineY();
        if (x.signum() < 0 || x.compareTo(p) >= 0 || y.signum() < 0 || y.compareTo(p) >= 0) {
            return false;
        }
        BigInteger left = y.multiply(y).mod(p);
        BigInteger right = x.multiply(x).add(curve.getA()).multiply(x).add(curve.getB()).mod(p);
        return left.equals(right);
    }

    private static KeyFactory keyFactory() {
        try {
            return KeyFactory.getInstance("EC");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

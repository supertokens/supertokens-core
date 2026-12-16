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
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.supertokens.jwt.exceptions.UnsupportedJWTSigningAlgorithmException;

import java.nio.charset.StandardCharsets;
import java.security.spec.InvalidKeySpecException;
import java.util.Base64;

/**
 * The asymmetric algorithms the core can sign JWTs with, and what each of them needs: key generation, the stored key
 * format, the java-jwt {@link Algorithm} to sign with, signature verification and the JWK export.
 *
 * <p>
 * Nothing in the core is wired to this yet: {@link io.supertokens.signingkeys.JWTSigningKey.SupportedAlgorithms}
 * still decides which keys exist and how tokens are signed.
 * </p>
 */
public enum SigningAlgorithm {
    /**
     * RSASSA-PKCS1-v1_5 with SHA-256 and an RSA 2048 key, as the core has always used.
     */
    RS256("RS256", "RS256", new Rs256Primitives()),

    /**
     * ECDSA with SHA-256 on P-256 (secp256r1). Signatures are the raw 64-byte R || S form.
     */
    ES256("ES256", "ES256", new Es256Primitives()),

    /**
     * Ed25519. The JWS identifier is the fully specified "Ed25519" of RFC 9864, never the deprecated "EdDSA".
     */
    ED25519("Ed25519", "Ed25519", new Ed25519Primitives()),

    /**
     * Falcon-512 as submitted to round 3 of the NIST post-quantum competition. This is not FN-DSA. It has no
     * registered JWS identifier, so it uses a collision-resistant name (RFC 7515 section 4.1.1).
     */
    FALCON_R3("Falcon-R3", "https://supertokens.com/jose/alg/falcon-512-round3", new FalconR3Primitives());

    private final String name;
    private final String jwsAlg;
    private final AlgorithmPrimitives primitives;

    SigningAlgorithm(String name, String jwsAlg, AlgorithmPrimitives primitives) {
        this.name = name;
        this.jwsAlg = jwsAlg;
        this.primitives = primitives;
    }

    /**
     * The canonical name: the value used in settings, APIs and storage.
     */
    public String getName() {
        return name;
    }

    /**
     * The identifier written to a JWS header's and a JWK's "alg". It is written exactly like this, never upper-cased.
     */
    public String getJwsAlg() {
        return jwsAlg;
    }

    /**
     * Finds an algorithm by its canonical name, ignoring case.
     */
    public static SigningAlgorithm fromName(String name) throws UnsupportedJWTSigningAlgorithmException {
        for (SigningAlgorithm algorithm : values()) {
            if (algorithm.name.equalsIgnoreCase(name)) {
                return algorithm;
            }
        }
        throw new UnsupportedJWTSigningAlgorithmException();
    }

    /**
     * Finds an algorithm by its JWS identifier. The match is exact.
     */
    public static SigningAlgorithm fromJwsAlg(String jwsAlg) throws UnsupportedJWTSigningAlgorithmException {
        for (SigningAlgorithm algorithm : values()) {
            if (algorithm.jwsAlg.equals(jwsAlg)) {
                return algorithm;
            }
        }
        throw new UnsupportedJWTSigningAlgorithmException();
    }

    public SigningKeyPair generateKeyPair() {
        return primitives.generateKeyPair();
    }

    /**
     * Parses a key pair in the stored format, {@code <public half>|<private half>}: see
     * {@link SigningKeyPair#toStoredString()}. A key of another type, curve or parameter set is rejected.
     *
     * <p>
     * Parsing signs nothing, and so does not check that the two halves belong together. For Falcon,
     * {@link #falconKeyPairMatches(SigningKeyPair)} does that, and a parsed Falcon key must pass it before it signs.
     * </p>
     */
    public SigningKeyPair parseKeyPair(String stored) throws InvalidKeySpecException {
        if (stored == null) {
            throw new InvalidKeySpecException("No key");
        }
        String[] halves = stored.split(primitives.storedHalvesSeparator(), -1);
        if (halves.length != 2) {
            throw new InvalidKeySpecException("Expected a public and a private half");
        }
        return new SigningKeyPair(parsePublicKey(halves[0]), parsePrivateKey(halves[1]));
    }

    /**
     * Parses the public half of a stored key pair.
     */
    public SigningPublicKey parsePublicKey(String encoded) throws InvalidKeySpecException {
        return primitives.parsePublicKey(encoded, decodeStoredHalf(encoded));
    }

    /**
     * Parses the private half of a stored key pair.
     */
    public SigningPrivateKey parsePrivateKey(String encoded) throws InvalidKeySpecException {
        return primitives.parsePrivateKey(encoded, decodeStoredHalf(encoded));
    }

    /**
     * The java-jwt algorithm that signs with the given key, so that every algorithm shares one JWS assembly path.
     * The returned object is for signing only.
     */
    public Algorithm getJwtAlgorithm(SigningPrivateKey privateKey) {
        if (privateKey.getAlgorithm() != this) {
            throw new IllegalArgumentException("Not a " + name + " key");
        }
        return primitives.jwtAlgorithm(privateKey);
    }

    /**
     * Verifies a signature over a JWS signing input. The checks in {@link SignatureChecks} run first, and a signature
     * that fails them never reaches the JDK or Bouncy Castle.
     *
     * @return true only if the key belongs to this algorithm and the signature is valid
     */
    public boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey) {
        if (signingInput == null || signature == null || publicKey == null || publicKey.getAlgorithm() != this) {
            return false;
        }
        return primitives.verify(signingInput, signature, publicKey);
    }

    /**
     * Exports a public key as a JWK. Member order is fixed, and binary members are base64url without padding.
     */
    public JsonObject toJwk(String kid, SigningPublicKey publicKey) {
        if (publicKey.getAlgorithm() != this) {
            throw new IllegalArgumentException("Not a " + name + " key");
        }
        return primitives.toJwk(kid, publicKey);
    }

    /**
     * Verifies a compact JWS against a key. The header's "alg" must be exactly the JWS identifier of the key's
     * algorithm, so a token can never choose how its signature is checked.
     *
     * <p>
     * Only the "alg" and the signature are checked. "typ", "kid" and the claims are the caller's.
     * </p>
     */
    public static boolean verifyJws(String jws, SigningPublicKey publicKey) {
        if (jws == null || publicKey == null) {
            return false;
        }
        String[] parts = jws.split("\\.", -1);
        if (parts.length != 3) {
            return false;
        }

        JsonElement headerAlg;
        byte[] signature;
        try {
            Base64.Decoder decoder = Base64.getUrlDecoder();
            JsonElement header = JsonParser.parseString(
                    new String(decoder.decode(parts[0]), StandardCharsets.UTF_8));
            if (!header.isJsonObject()) {
                return false;
            }
            headerAlg = header.getAsJsonObject().get("alg");
            signature = decoder.decode(parts[2]);
        } catch (IllegalArgumentException | JsonParseException e) {
            return false;
        }

        SigningAlgorithm algorithm = publicKey.getAlgorithm();
        if (headerAlg == null || !headerAlg.isJsonPrimitive() || !headerAlg.getAsJsonPrimitive().isString()
                || !algorithm.jwsAlg.equals(headerAlg.getAsString())) {
            return false;
        }

        return algorithm.verify((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8), signature, publicKey);
    }

    /**
     * The Falcon pair check: signs a fixed message with the private half and verifies it with the public half.
     *
     * <p>
     * A Falcon key is stored as two independent halves, and parsing can't tell whether they belong together. This
     * costs one Falcon signature, so run it once when a stored key is loaded, never per token.
     * </p>
     *
     * <p>
     * Parsing can't tell either whether the private half is a Falcon private key at all, and signing with one that
     * is not may never return. This check finds out without signing, so a parsed key must pass it before it signs.
     * </p>
     *
     * @return true if the two halves belong to the same key pair; false if they don't, or if the private half is
     *         not a Falcon private key
     */
    public static boolean falconKeyPairMatches(SigningKeyPair keyPair) {
        if (keyPair.getAlgorithm() != FALCON_R3) {
            throw new IllegalArgumentException("Not a " + FALCON_R3.name + " key pair");
        }
        return FalconR3Primitives.keyPairMatches(keyPair);
    }

    private static byte[] decodeStoredHalf(String encoded) throws InvalidKeySpecException {
        if (encoded == null) {
            throw new InvalidKeySpecException("No key");
        }
        try {
            return Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new InvalidKeySpecException("The key is not base64");
        }
    }
}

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
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import java.util.Base64;

/**
 * What one {@link SigningAlgorithm} value is made of. {@link SigningAlgorithm} checks that a key belongs to the
 * algorithm before it calls in here.
 */
abstract class AlgorithmPrimitives {

    abstract SigningKeyPair generateKeyPair();

    /**
     * @param encoded the stored public half
     * @param decoded the same half, base64-decoded
     */
    abstract SigningPublicKey parsePublicKey(String encoded, byte[] decoded) throws InvalidKeySpecException;

    /**
     * @param encoded the stored private half
     * @param decoded the same half, base64-decoded
     */
    abstract SigningPrivateKey parsePrivateKey(String encoded, byte[] decoded) throws InvalidKeySpecException;

    abstract Algorithm jwtAlgorithm(SigningPrivateKey privateKey);

    abstract boolean verify(byte[] signingInput, byte[] signature, SigningPublicKey publicKey);

    abstract JsonObject toJwk(String kid, SigningPublicKey publicKey);

    /**
     * A regular expression for what separates the two halves of a stored key pair.
     */
    String storedHalvesSeparator() {
        return "\\|";
    }

    static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * The big-endian bytes of a positive integer, without the sign byte BigInteger may add.
     */
    static byte[] unsignedBytes(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            return Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return bytes;
    }

    /**
     * The big-endian bytes of a positive integer, padded with zeros on the left to the given length.
     */
    static byte[] unsignedBytes(BigInteger value, int length) {
        byte[] bytes = unsignedBytes(value);
        if (bytes.length > length) {
            throw new IllegalArgumentException("The integer does not fit in " + length + " bytes");
        }
        byte[] padded = new byte[length];
        System.arraycopy(bytes, 0, padded, length - bytes.length, bytes.length);
        return padded;
    }
}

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

import org.bouncycastle.pqc.crypto.falcon.FalconPrivateKeyParameters;

import java.security.PrivateKey;

/**
 * A parsed private key of one {@link SigningAlgorithm}. Instances come from {@link SigningAlgorithm#generateKeyPair()}
 * and the algorithm's parse methods, so the key is always of the algorithm's type, curve or parameter set.
 */
public final class SigningPrivateKey {
    private final SigningAlgorithm algorithm;
    private final String encoded;

    // RS256, ES256 and Ed25519
    private final PrivateKey jcaKey;

    // Falcon-R3
    private final FalconPrivateKeyParameters falconKey;

    SigningPrivateKey(SigningAlgorithm algorithm, String encoded, PrivateKey jcaKey) {
        this.algorithm = algorithm;
        this.encoded = encoded;
        this.jcaKey = jcaKey;
        this.falconKey = null;
    }

    SigningPrivateKey(SigningAlgorithm algorithm, String encoded, FalconPrivateKeyParameters falconKey) {
        this.algorithm = algorithm;
        this.encoded = encoded;
        this.jcaKey = null;
        this.falconKey = falconKey;
    }

    public SigningAlgorithm getAlgorithm() {
        return algorithm;
    }

    /**
     * The private half of the stored format, in standard base64: PKCS#8 for RS256, ES256 and Ed25519, and the
     * 1281-byte round-3 private key for Falcon-R3.
     */
    public String getEncoded() {
        return encoded;
    }

    PrivateKey getJcaKey() {
        return jcaKey;
    }

    FalconPrivateKeyParameters getFalconKey() {
        return falconKey;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof SigningPrivateKey)) {
            return false;
        }
        SigningPrivateKey otherKey = (SigningPrivateKey) other;
        return algorithm == otherKey.algorithm && encoded.equals(otherKey.encoded);
    }

    @Override
    public int hashCode() {
        return 31 * algorithm.hashCode() + encoded.hashCode();
    }

    @Override
    public String toString() {
        // never the key material
        return "SigningPrivateKey(" + algorithm.getName() + ")";
    }
}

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

import org.bouncycastle.pqc.crypto.falcon.FalconPublicKeyParameters;

import java.security.PublicKey;

/**
 * A parsed public key of one {@link SigningAlgorithm}. Instances come from {@link SigningAlgorithm#generateKeyPair()}
 * and the algorithm's parse methods, so the key is always of the algorithm's type, curve or parameter set.
 */
public final class SigningPublicKey {
    private final SigningAlgorithm algorithm;
    private final String encoded;

    // RS256, ES256 and Ed25519
    private final PublicKey jcaKey;

    // Falcon-R3: the round-3 encoding as stored, and the same key as Bouncy Castle takes it
    private final byte[] falconEncoding;
    private final FalconPublicKeyParameters falconKey;

    SigningPublicKey(SigningAlgorithm algorithm, String encoded, PublicKey jcaKey) {
        this.algorithm = algorithm;
        this.encoded = encoded;
        this.jcaKey = jcaKey;
        this.falconEncoding = null;
        this.falconKey = null;
    }

    SigningPublicKey(SigningAlgorithm algorithm, String encoded, byte[] falconEncoding,
                     FalconPublicKeyParameters falconKey) {
        this.algorithm = algorithm;
        this.encoded = encoded;
        this.jcaKey = null;
        this.falconEncoding = falconEncoding;
        this.falconKey = falconKey;
    }

    public SigningAlgorithm getAlgorithm() {
        return algorithm;
    }

    /**
     * The public half of the stored format, in standard base64: the X.509 SubjectPublicKeyInfo for RS256, ES256 and
     * Ed25519, and the 897-byte round-3 public key for Falcon-R3.
     */
    public String getEncoded() {
        return encoded;
    }

    PublicKey getJcaKey() {
        return jcaKey;
    }

    byte[] getFalconEncoding() {
        return falconEncoding;
    }

    FalconPublicKeyParameters getFalconKey() {
        return falconKey;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof SigningPublicKey)) {
            return false;
        }
        SigningPublicKey otherKey = (SigningPublicKey) other;
        return algorithm == otherKey.algorithm && encoded.equals(otherKey.encoded);
    }

    @Override
    public int hashCode() {
        return 31 * algorithm.hashCode() + encoded.hashCode();
    }
}

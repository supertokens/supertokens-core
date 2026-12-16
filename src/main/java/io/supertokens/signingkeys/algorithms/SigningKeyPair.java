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

/**
 * The two halves of a signing key of one {@link SigningAlgorithm}.
 */
public final class SigningKeyPair {
    private final SigningPublicKey publicKey;
    private final SigningPrivateKey privateKey;

    SigningKeyPair(SigningPublicKey publicKey, SigningPrivateKey privateKey) {
        if (publicKey.getAlgorithm() != privateKey.getAlgorithm()) {
            throw new IllegalArgumentException("The two halves are of different algorithms");
        }
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    public SigningAlgorithm getAlgorithm() {
        return publicKey.getAlgorithm();
    }

    public SigningPublicKey getPublicKey() {
        return publicKey;
    }

    public SigningPrivateKey getPrivateKey() {
        return privateKey;
    }

    /**
     * The stored format: {@code <public half>|<private half>}, both in standard base64.
     *
     * <ul>
     * <li>RS256, ES256 and Ed25519: the X.509 SubjectPublicKeyInfo and the PKCS#8 private key, the format RSA keys
     * have always used.</li>
     * <li>Falcon-R3: the round-3 encodings. The public key is 897 bytes starting 0x09. The private key is 1281 bytes
     * starting 0x59, followed by f, g and F.</li>
     * </ul>
     */
    public String toStoredString() {
        return publicKey.getEncoded() + "|" + privateKey.getEncoded();
    }

    @Override
    public String toString() {
        // never the key material
        return "SigningKeyPair(" + getAlgorithm().getName() + ")";
    }
}

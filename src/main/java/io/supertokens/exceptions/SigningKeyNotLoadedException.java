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


package io.supertokens.exceptions;

/**
 * A token names a signing key that this core instance has not loaded, and the instance did not reload its keys to
 * look for it. The token may be valid: another core instance may have created the key. That is different from an
 * invalid token, which every other {@link TryRefreshTokenException} means.
 */
public class SigningKeyNotLoadedException extends TryRefreshTokenException {

    private static final long serialVersionUID = 1L;

    // the "alg" of the token's header, exactly as written
    public final String headerAlg;

    public SigningKeyNotLoadedException(String headerAlg) {
        super("Key not found");
        this.headerAlg = headerAlg;
    }
}

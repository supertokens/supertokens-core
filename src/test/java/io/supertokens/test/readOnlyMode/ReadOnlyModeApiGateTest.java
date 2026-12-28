/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 *
 */

package io.supertokens.test.readOnlyMode;

import io.supertokens.webserver.WebserverAPI;
import io.supertokens.webserver.api.core.ApiVersionAPI;
import io.supertokens.webserver.api.core.GlobalRequestStatsAPI;
import io.supertokens.webserver.api.core.HelloAPI;
import io.supertokens.webserver.api.core.JWKSPublicAPI;
import io.supertokens.webserver.api.core.LivezAPI;
import io.supertokens.webserver.api.core.ReadyzAPI;
import io.supertokens.webserver.api.session.RefreshSessionAPI;
import org.junit.Test;
import org.reflections.Reflections;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * Which APIs a read-only core serves is decided by {@link WebserverAPI#isAvailableInReadOnlyMode()}, and the default
 * is "no". This test makes the list of the APIs that say "yes" explicit, so that adding one to it is a change that
 * is seen here.
 */
public class ReadOnlyModeApiGateTest {

    private static final Set<String> APIs_AVAILABLE_IN_READ_ONLY_MODE = new TreeSet<>(Set.of(
            RefreshSessionAPI.class.getName(),
            HelloAPI.class.getName(),
            LivezAPI.class.getName(),
            ReadyzAPI.class.getName(),
            JWKSPublicAPI.class.getName(),
            ApiVersionAPI.class.getName(),
            GlobalRequestStatsAPI.class.getName()));

    @Test
    public void exactlyTheseApisSayThatTheyAreAvailableInReadOnlyMode() {
        Set<Class<? extends WebserverAPI>> apis = new Reflections("io.supertokens").getSubTypesOf(
                WebserverAPI.class);

        Set<String> thatOverrideIt = new TreeSet<>();
        for (Class<? extends WebserverAPI> api : apis) {
            for (Method method : api.getDeclaredMethods()) {
                if (method.getName().equals("isAvailableInReadOnlyMode")) {
                    thatOverrideIt.add(api.getName());
                }
            }
        }

        assertEquals(APIs_AVAILABLE_IN_READ_ONLY_MODE, thatOverrideIt);
    }

    @Test
    public void noOtherApiInheritsItFromOneOfThem() {
        Set<Class<? extends WebserverAPI>> apis = new Reflections("io.supertokens").getSubTypesOf(
                WebserverAPI.class);

        Set<Class<?>> subclasses = new HashSet<>();
        for (Class<? extends WebserverAPI> api : apis) {
            Class<?> superclass = api.getSuperclass();
            while (superclass != null && WebserverAPI.class.isAssignableFrom(superclass)) {
                if (superclass != WebserverAPI.class) {
                    subclasses.add(superclass);
                }
                superclass = superclass.getSuperclass();
            }
        }

        for (String name : APIs_AVAILABLE_IN_READ_ONLY_MODE) {
            try {
                assertFalse(name + " has a subclass, which would be served in read-only mode as well",
                        subclasses.contains(Class.forName(name)));
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    public void anApiThatSaysNothingIsNotAvailable() {
        class AnyApi extends WebserverAPI {
            AnyApi() {
                super(null, "");
            }

            boolean isAvailable() {
                return isAvailableInReadOnlyMode();
            }

            @Override
            public String getPath() {
                return "/any";
            }
        }

        // Protected, so it is asked through a subclass; the subclasses that answer yes are covered by the
        // other read-only mode tests.
        assertFalse(new AnyApi().isAvailable());
    }
}

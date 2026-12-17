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

package io.supertokens.test;

import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.cacheInvalidation.CacheInvalidation;
import io.supertokens.featureflag.EEFeatureFlagInterface;
import io.supertokens.featureflag.EE_FEATURES;
import io.supertokens.featureflag.FeatureFlag;
import io.supertokens.pluginInterface.KeyValueInfo;
import io.supertokens.pluginInterface.STORAGE_TYPE;
import io.supertokens.pluginInterface.Storage;
import io.supertokens.pluginInterface.multitenancy.AppIdentifier;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.storageLayer.StorageLayer;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * The enabled paid features of an app are cached for hours. A reload (as a cache invalidation message causes) must
 * not be undone by a read of the old value that was already on its way.
 */
public class EnabledFeaturesCacheTest {

    private static final String FEATURE_FLAG_KEY = "FEATURE_FLAG";

    @Rule
    public TestRule watchman = Utils.getOnFailure();

    @Rule
    public TestRule retryFlaky = Utils.retryFlakyTest();

    @AfterClass
    public static void afterTesting() {
        Utils.afterTesting();
    }

    @Before
    public void beforeEach() {
        Utils.reset();
    }

    @Test
    public void aReadThatStartedBeforeAReloadDoesNotReplaceWhatTheReloadCached() throws Exception {
        // the reload is called directly below; without the listener, no reload of its own (the one after it
        // connects) can fill the cache in between
        Utils.setValueInConfig("cache_invalidation_notifications_enabled", "false");
        TestingProcessManager.TestingProcess process = TestingProcessManager.startIsolatedProcess(
                new String[]{"../"});
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STARTED));
        Main main = process.getProcess();
        EEFeatureFlagInterface eeFeatureFlag = FeatureFlag.getInstance(main).getEeFeatureFlagInstance();
        if (eeFeatureFlag == null || StorageLayer.getStorage(main).getType() != STORAGE_TYPE.SQL) {
            return;
        }

        Storage storage = StorageLayer.getBaseStorage(main);
        storage.setKeyValue(TenantIdentifier.BASE_TENANT, FEATURE_FLAG_KEY, new KeyValueInfo("[]"));

        // a storage whose read of the enabled features, on one thread, has its answer but does not hand it over yet
        AtomicReference<Thread> slowReader = new AtomicReference<>();
        CountDownLatch oldValueRead = new CountDownLatch(1);
        CountDownLatch handOver = new CountDownLatch(1);
        Storage slowStorage = (Storage) Proxy.newProxyInstance(storage.getClass().getClassLoader(),
                allInterfacesOf(storage.getClass()), (proxy, method, args) -> {
                    Object result;
                    try {
                        result = method.invoke(storage, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("getKeyValue") && Thread.currentThread() == slowReader.get()) {
                        oldValueRead.countDown();
                        handOver.await();
                    }
                    return result;
                });

        AtomicReference<Exception> readerFailure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                // until this thread's read is one that went to the database (anything else that reads the
                // features meanwhile may have filled the cache first)
                while (oldValueRead.getCount() > 0) {
                    eeFeatureFlag.updateEnabledFeaturesValueReadFromDbTime(-1);
                    eeFeatureFlag.getEnabledFeatures();
                }
            } catch (Exception e) {
                readerFailure.set(e);
            }
        });
        slowReader.set(reader);

        setBaseStorage(main, slowStorage);
        try {
            reader.start();
            assertTrue(oldValueRead.await(10, TimeUnit.SECONDS));

            // the features change, and the core reloads them as it does on the message of the core that changed them
            storage.setKeyValue(TenantIdentifier.BASE_TENANT, FEATURE_FLAG_KEY,
                    new KeyValueInfo("[\"MULTI_TENANCY\"]"));
            Method reload = CacheInvalidation.class.getDeclaredMethod("reloadFeatureFlag", AppIdentifier.class);
            reload.setAccessible(true);
            reload.invoke(CacheInvalidation.getInstance(main), TenantIdentifier.BASE_TENANT.toAppIdentifier());
            assertTrue(Arrays.asList(eeFeatureFlag.getEnabledFeatures()).contains(EE_FEATURES.MULTI_TENANCY));

            handOver.countDown();
            reader.join(10000);
            assertFalse(reader.isAlive());
            assertNull(readerFailure.get());
            assertTrue("the older read replaced what the reload had cached",
                    Arrays.asList(eeFeatureFlag.getEnabledFeatures()).contains(EE_FEATURES.MULTI_TENANCY));
        } finally {
            handOver.countDown();
            setBaseStorage(main, storage);
        }

        process.kill();
        assertNotNull(process.checkOrWaitForEvent(ProcessState.PROCESS_STATE.STOPPED));
    }

    private static void setBaseStorage(Main main, Storage storage) throws Exception {
        Object storageLayer = main.getResourceDistributor()
                .getResource(TenantIdentifier.BASE_TENANT, StorageLayer.RESOURCE_KEY);
        Field field = StorageLayer.class.getDeclaredField("storage");
        field.setAccessible(true);
        field.set(storageLayer, storage);
    }

    private static Class<?>[] allInterfacesOf(Class<?> type) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            interfaces.addAll(Arrays.asList(c.getInterfaces()));
        }
        return interfaces.toArray(new Class<?>[0]);
    }
}

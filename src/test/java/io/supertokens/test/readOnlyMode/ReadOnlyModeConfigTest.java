/*
 *    Copyright (c) 2026, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License.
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

import io.supertokens.Main;
import io.supertokens.ProcessState;
import io.supertokens.ProcessState.PROCESS_STATE;
import io.supertokens.cliOptions.CLIOptions;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.pluginInterface.StorageInitMode;
import io.supertokens.readOnlyMode.ReadOnlyMode;
import io.supertokens.test.TestingProcessManager;
import io.supertokens.test.TestingProcessManager.TestingProcess;
import io.supertokens.test.Utils;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ReadOnlyModeConfigTest extends ReadOnlyModeTestBase {

    @Test
    public void byDefaultTheCoreIsNotInReadOnlyMode() throws Exception {
        TestingProcess process = startProcess();

        CoreConfig config = Config.getBaseConfig(process.getProcess());
        assertFalse(config.isReadOnlyMode());
        assertFalse(ReadOnlyMode.isEnabled(process.getProcess()));
        assertEquals(StorageInitMode.READ_WRITE, ReadOnlyMode.storageInitMode(process.getProcess()));
        assertEquals(1800, config.getReadOnlyModeAccessTokenValidityInSeconds());
        assertEquals(1800 * 1000L, config.getReadOnlyModeAccessTokenValidityInMillis());
        assertTrue(config.isReadOnlyModeReturnsRefreshToken());

        stop(process);
    }

    @Test
    public void valuesAreReadFromTheConfigFile() throws Exception {
        // A read-only core needs a database that a read-write core has set up.
        stop(startProcess());
        Utils.setValueInConfig("read_only_mode", "true");
        Utils.setValueInConfig("read_only_mode_access_token_validity_seconds", "90");
        Utils.setValueInConfig("read_only_mode_returns_refresh_token", "false");

        TestingProcess process = startProcess();

        CoreConfig config = Config.getBaseConfig(process.getProcess());
        assertTrue(config.isReadOnlyMode());
        assertTrue(ReadOnlyMode.isEnabled(process.getProcess()));
        assertEquals(StorageInitMode.READ_ONLY, ReadOnlyMode.storageInitMode(process.getProcess()));
        assertEquals(90, config.getReadOnlyModeAccessTokenValidityInSeconds());
        assertEquals(90 * 1000L, config.getReadOnlyModeAccessTokenValidityInMillis());
        assertFalse(config.isReadOnlyModeReturnsRefreshToken());

        stop(process);
    }

    @Test
    public void aValidityBelowOneSecondIsRejectedAtStartup() throws Exception {
        Utils.setValueInConfig("read_only_mode_access_token_validity_seconds", "0");

        TestingProcess process = TestingProcessManager.startIsolatedProcess(new String[]{"../"});
        ProcessState.EventAndException failure = process.checkOrWaitForEvent(PROCESS_STATE.INIT_FAILURE);

        assertNotNull(failure);
        assertEquals("'read_only_mode_access_token_validity_seconds' must be >= 1. The config file can be found "
                + "here: " + configFileLocation(process.getProcess()), failure.exception.getCause().getMessage());
        stop(process);
    }

    @Test
    public void theEnvironmentVariableTurnsTheModeOn() throws Exception {
        stop(startProcess());
        String original = setEnvironmentVariable("READ_ONLY_MODE", "true");
        try {
            TestingProcess process = startProcess();

            assertTrue(Config.getBaseConfig(process.getProcess()).isReadOnlyMode());
            assertOnlyTheTenantReloadJobRuns(process.getProcess());

            stop(process);
        } finally {
            restoreEnvironmentVariable("READ_ONLY_MODE", original);
        }
    }

    // The same location the core itself puts into the message.
    private static String configFileLocation(Main process) {
        return new File(CLIOptions.get(process).getInstallationPath() + "config.yaml")
                .getAbsolutePath();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> writableEnvironment() throws Exception {
        Map<String, String> environment = System.getenv();
        Field field = environment.getClass().getDeclaredField("m");
        field.setAccessible(true);
        return (Map<String, String>) field.get(environment);
    }

    private static String setEnvironmentVariable(String name, String value) throws Exception {
        String original = System.getenv(name);
        writableEnvironment().put(name, value);
        return original;
    }

    private static void restoreEnvironmentVariable(String name, String original) throws Exception {
        if (original == null) {
            writableEnvironment().remove(name);
        } else {
            writableEnvironment().put(name, original);
        }
    }
}

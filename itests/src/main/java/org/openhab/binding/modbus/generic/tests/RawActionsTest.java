/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.modbus.generic.tests;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.openhab.core.automation.module.script.ScriptExtensionProvider;
import org.openhab.core.automation.module.script.defaultscope.ScriptThingActions;

/**
 * Look up the actions as a script does and check the complete request PDUs.
 *
 * @author Sami Salonen - Integration tests
 */
@NonNullByDefault
public class RawActionsTest extends GenericWireFixture {
    private static void acknowledged(@Nullable Object result) throws Exception {
        assertNotNull(assertInstanceOf(Future.class, result).get(5, TimeUnit.SECONDS));
    }

    private Object actions() throws Exception {
        load("""
                version: 1
                things:
                  modbus:generic:generic-test:device:
                    bridge: modbus:tcp:generic-test
                    config: { addressing: 1, writeMultiple: true, maxTries: 1 }
                    channels:
                      state:
                        itemType: Number
                        config: { address: 100, scale: 0.1 }
                """);
        var provider = getServices(ScriptExtensionProvider.class, ref -> true).stream()
                .filter(p -> p.getTypes().contains("actions")).findFirst().orElseThrow();
        var scripts = assertInstanceOf(ScriptThingActions.class, provider.get("generic-test", "actions"));
        waitForAssert(() -> assertNotNull(scripts.get("modbus", DEVICE.toString())));
        return requireNonNull(scripts.get("modbus", DEVICE.toString()));
    }

    @Test
    public void exceptionResponseFailsTheFuture() throws Exception {
        invalidWriteAddresses.add(110);
        var actions = actions();
        var write = actions.getClass().getMethod("writeHoldingRegister", int.class, int.class);
        Future<?> result = assertInstanceOf(Future.class, write.invoke(actions, 110, 42));
        assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        expectWrite("06006e002a");
    }

    @Test
    public void arrayLengthDoesNotChooseTheFunctionCode() throws Exception {
        var actions = actions();
        // The binding implementation is private to its OSGi bundle.
        var type = actions.getClass();
        var coils = type.getMethod("writeCoils", int.class, boolean[].class);
        var words = type.getMethod("writeHoldingRegisters", int.class, int[].class);
        acknowledged(type.getMethod("writeCoil", int.class, boolean.class).invoke(actions, 0, true));
        acknowledged(coils.invoke(actions, 1, new boolean[] { false }));
        acknowledged(type.getMethod("writeHoldingRegister", int.class, int.class).invoke(actions, 100, 65535));
        acknowledged(words.invoke(actions, 101, new int[] { 0x1234 }));
        acknowledged(
                coils.invoke(actions, 2, new boolean[] { true, false, true, false, false, false, false, false, true }));
        acknowledged(words.invoke(actions, 102, new int[] { 0x8000, 0x1234 }));
        expectWrite("050000ff00");
        expectWrite("0f000100010100");
        expectWrite("060064ffff");
        expectWrite("1000650001021234");
        expectWrite("0f00020009020501");
        expectWrite("10006600020480001234");
    }
}

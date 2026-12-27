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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.core.library.types.StringType;

/**
 * Read a binary record through native YAML and an Item link.
 *
 * @author Sami Salonen - Initial contribution
 */
@NonNullByDefault
public class HexRecordTest extends GenericWireFixture {
    @Override
    protected int expectedReadLength(int address) {
        assertEquals(300, address);
        return 2;
    }

    @Test
    public void preservesBinaryInputRecord() throws Exception {
        registers.put(300, 1);
        registers.put(301, 0xABCD);
        load("""
                version: 1
                things:
                  modbus:generic:generic-test:device:
                    bridge: modbus:tcp:generic-test
                    channels:
                      record:
                        itemType: String
                        config: { inputType: input, address: 300, dataType: hex, count: 2, swap: none }
                items:
                  GenericYamlValue:
                    type: String
                    channel: modbus:generic:generic-test:device:record
                """);
        waitForAssert(() -> assertEquals(new StringType("0001ABCD"), requireNonNull(items.get(ITEM)).getState()));
    }
}

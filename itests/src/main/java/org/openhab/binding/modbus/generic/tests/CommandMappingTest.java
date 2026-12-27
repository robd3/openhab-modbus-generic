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
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;

/**
 * Command routing through native YAML, linked Items and the Modbus transport.
 *
 * @author Robert Danzmayr - Initial contribution
 * @author Sami Salonen - Integration tests
 */
@NonNullByDefault
public class CommandMappingTest extends GenericWireFixture {
    private void configure(String itemType, String mapping) throws Exception {
        load("""
                version: 1
                things:
                  modbus:generic:generic-test:device:
                    bridge: modbus:tcp:generic-test
                    config: { scanInterval: 0, maxTries: 1 }
                    channels:
                      state:
                        itemType: %1$s
                        config: { address: 100, bit: 3, write: always, %2$s }
                items:
                  GenericYamlValue:
                    type: %1$s
                    channel: modbus:generic:generic-test:device:state
                """.formatted(itemType, mapping));
    }

    @Test
    public void holdingBitControlsCoil() throws Exception {
        registers.put(100, 8);
        configure("Switch", "commandType: coil, commandAddress: 200");
        waitForAssert(() -> assertEquals(OnOffType.ON, requireNonNull(items.get(ITEM)).getState()));
        events.post(ItemEventFactory.createCommandEvent(ITEM, OnOffType.OFF));
        expectWrite("0500c80000");
    }

    @Test
    public void preservesOtherBitsOfTheDestination() throws Exception {
        registers.put(100, 8);
        registers.put(200, 0xa57f);
        configure("Number",
                "bitLength: 2, commandType: holding, commandAddress: 200, commandBit: 6, commandBitLength: 2");
        waitForAssert(() -> assertEquals(new DecimalType(1), requireNonNull(items.get(ITEM)).getState()));
        events.post(ItemEventFactory.createCommandEvent(ITEM, new DecimalType(2)));
        // Replace bits 6 and 7 (01 -> 10) of 0xa57f at address 200.
        expectWrite("0600c8a5bf");
    }

    @Test
    public void redundantCommandAddressKeepsTheOriginalField() throws Exception {
        registers.put(100, 0xa505);
        configure("Switch", "commandType: auto, commandAddress: 100");
        waitForAssert(() -> assertEquals(OnOffType.OFF, requireNonNull(items.get(ITEM)).getState()));
        events.post(ItemEventFactory.createCommandEvent(ITEM, OnOffType.ON));
        expectWrite("060064a50d");
    }
}

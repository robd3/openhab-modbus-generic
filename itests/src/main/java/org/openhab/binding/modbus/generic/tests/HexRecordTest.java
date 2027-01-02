/*
 * Copyright (c) 2010-2027 Contributors to the openHAB project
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

import java.util.Hashtable;
import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.transform.TransformationService;
import org.openhab.core.types.UnDefType;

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

    @Test
    public void transformsTankReadingsIntoTypedItemStates() throws Exception {
        // Use the real transformation chain with a local service in place of a scripting add-on.
        TransformationService tank = (function, input) -> switch (function) {
            case "percent" -> {
                int level = Integer.parseInt(input.substring(0, 4), 16);
                int capacity = Integer.parseInt(input.substring(4), 16);
                yield capacity == 0 || level > capacity ? "UNDEF" : Integer.toString(100 * level / capacity);
            }
            case "alarm" -> "UNDEF".equals(input) ? input : Integer.parseInt(input) >= 90 ? "ON" : "OFF";
            case "contact" -> "UNDEF".equals(input) ? input : Integer.parseInt(input) >= 90 ? "OPEN" : "CLOSED";
            default -> throw new IllegalArgumentException(function);
        };
        registerService(tank, TransformationService.class.getName(),
                new Hashtable<>(Map.of(TransformationService.SERVICE_PROPERTY_NAME, "TANK")));
        registers.put(300, 899);
        registers.put(301, 1000);
        load("""
                version: 1
                things:
                  modbus:generic:generic-test:device:
                    bridge: modbus:tcp:generic-test
                    config: { scanInterval: 0.25 }
                    channels:
                      alarm:
                        itemType: Switch
                        config: { address: 300, dataType: hex, count: 2, readTransform: "TANK:percent  ∩  TANK:alarm" }
                      contact:
                        itemType: Contact
                        config: { address: 300, dataType: hex, count: 2, readTransform: "TANK:percent  ∩  TANK:contact" }
                      level:
                        itemType: Dimmer
                        config: { address: 300, dataType: hex, count: 2, readTransform: "TANK:percent" }
                      position:
                        itemType: Rollershutter
                        config: { address: 300, dataType: hex, count: 2, readTransform: "TANK:percent" }
                items:
                  TankAlarm:
                    type: Switch
                    channel: modbus:generic:generic-test:device:alarm
                  TankContact:
                    type: Contact
                    channel: modbus:generic:generic-test:device:contact
                  TankLevel:
                    type: Dimmer
                    channel: modbus:generic:generic-test:device:level
                  TankPosition:
                    type: Rollershutter
                    channel: modbus:generic:generic-test:device:position
                """);
        expectTank(89, OnOffType.OFF, OpenClosedType.CLOSED);
        registers.put(300, 900);
        expectTank(90, OnOffType.ON, OpenClosedType.OPEN);
        registers.put(301, 0);
        waitForAssert(() -> {
            for (String item : new String[] { "TankAlarm", "TankContact", "TankLevel", "TankPosition" }) {
                assertEquals(UnDefType.UNDEF, requireNonNull(items.get(item)).getState());
            }
        });
        registers.put(301, 1200);
        expectTank(75, OnOffType.OFF, OpenClosedType.CLOSED);
    }

    private void expectTank(int percent, OnOffType alarm, OpenClosedType contact) {
        waitForAssert(() -> {
            assertEquals(alarm, requireNonNull(items.get("TankAlarm")).getState());
            assertEquals(contact, requireNonNull(items.get("TankContact")).getState());
            assertEquals(new PercentType(percent), requireNonNull(items.get("TankLevel")).getState());
            assertEquals(new PercentType(percent), requireNonNull(items.get("TankPosition")).getState());
        });
    }
}

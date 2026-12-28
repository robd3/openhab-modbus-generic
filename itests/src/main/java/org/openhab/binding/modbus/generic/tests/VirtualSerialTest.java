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

import java.util.Map;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.thing.ThingUID;

/**
 * Exchange RTU frames with the two units simulated by the integration test runner.
 *
 * @author Sami Salonen - Initial contribution
 */
@NonNullByDefault
public class VirtualSerialTest extends GenericWireFixture {
    private static final String SERIAL_PORTS = "gnu.io.rxtx.SerialPorts";
    private @Nullable String previousPorts;

    @Override
    protected void setUpBridge() {
        String port = requireNonNull(System.getenv("GENERIC_RTU_PORT"), "Run with itests/run.py");
        previousPorts = System.setProperty(SERIAL_PORTS, port);
        addBridge("serial", new ThingUID("modbus:serial:generic-test"), Map.of("port", port, "baud", 9600, "dataBits",
                8, "stopBits", "1.0", "parity", "none", "encoding", "rtu", "id", 3));
    }

    @AfterEach
    public void restorePorts() {
        String previous = previousPorts;
        if (previous == null) {
            System.clearProperty(SERIAL_PORTS);
        } else {
            System.setProperty(SERIAL_PORTS, previous);
        }
    }

    @Test
    public void routesReadsAndWritesToInheritedAndOverriddenUnits() throws Exception {
        load("""
                version: 1
                things:
                  modbus:generic:generic-test:device:
                    bridge: modbus:serial:generic-test
                    config: { scanInterval: 0.25 }
                    channels:
                      speed:
                        itemType: Number
                        config: { address: 100, write: always, min: 0, max: 100 }
                  modbus:generic:generic-test:second:
                    bridge: modbus:serial:generic-test
                    config: { slave: 7, scanInterval: 0.25 }
                    channels:
                      speed:
                        itemType: Number
                        config: { address: 100, write: always, min: 0, max: 100 }
                items:
                  FirstFanSpeed:
                    type: Number
                    channel: modbus:generic:generic-test:device:speed
                  SecondFanSpeed:
                    type: Number
                    channel: modbus:generic:generic-test:second:speed
                """);
        expectSpeeds(25, 50);
        events.post(ItemEventFactory.createCommandEvent("SecondFanSpeed", new DecimalType(60)));
        expectSpeeds(25, 60);
        events.post(ItemEventFactory.createCommandEvent("FirstFanSpeed", new DecimalType(30)));
        expectSpeeds(30, 60);
    }

    private void expectSpeeds(int first, int second) {
        waitForAssert(() -> {
            assertEquals(new DecimalType(first), requireNonNull(items.get("FirstFanSpeed")).getState());
            assertEquals(new DecimalType(second), requireNonNull(items.get("SecondFanSpeed")).getState());
        });
    }
}

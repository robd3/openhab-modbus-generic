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
package org.openhab.binding.modbus.generic.internal;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;

/**
 * Tests that status texts survive the way core parses their arguments.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
class StatusTextTest {

    /** Splits the arguments like ThingStatusInfoI18nLocalizationService does. */
    private static String[] coreArgs(String description) {
        String[] parts = description.split("\\s+", 2);
        return Arrays.stream(parts[1].replaceAll("\\[|\\]|\"", "").split(",")).map(String::trim).toArray(String[]::new);
    }

    @Test
    void commasAndBracketsStayInOneArgument() {
        String[] args = coreArgs(GenericHandlerBase.text("status.unexpected-values",
                "state: 450 not in 390,391,449; mode: \"x\" not in [0..3], or off"));
        assertEquals(1, args.length);
        assertEquals("state: 450 not in 390/391/449; mode: 'x' not in (0..3)/or off", args[0]);
    }
}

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

import java.util.Map;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.thing.ThingTypeUID;

/**
 * Constants of the Modbus Generic binding. Like the other Modbus extensions it shares the binding id {@code modbus}
 * and runs on the existing {@code modbus:tcp} and {@code modbus:serial} bridges.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
public class GenericBindingConstants {

    public static final String BINDING_ID = "modbus";

    public static final ThingTypeUID THING_TYPE_GENERIC = new ThingTypeUID(BINDING_ID, "generic");

    public static final String CHANNEL_TYPE_NUMBER = "number";
    public static final String CHANNEL_TYPE_TIMESTAMP = "timestamp";

    /** Prefix of the channel type ids up to 5.3.0-beta4, e.g. {@code generic-number}. */
    public static final String LEGACY_CHANNEL_TYPE_PREFIX = "generic-";
    /** Channel parameters that were renamed after 5.3.0-beta4, old name to new name. */
    public static final Map<String, String> RENAMED_PARAMETERS = Map.of("unitOfMeasurement", "unit", "minValue",
            "min", "maxValue", "max");

    public static final String PROPERTY_SPLIT_POINTS = "splitPoints";
    public static final String PROPERTY_BLOCKS = "blocks";
    public static final String PROPERTY_REQUESTS_PER_MINUTE = "requestsPerMinute";

    /** Fixed channels with statistics. */
    public static final String CHANNEL_READS = "reads";
    public static final String CHANNEL_READ_ERRORS = "read-errors";
    public static final String CHANNEL_WRITES = "writes";
    public static final String CHANNEL_WRITES_SKIPPED = "writes-skipped";
    public static final String CHANNEL_WRITE_ERRORS = "write-errors";
    public static final String CHANNEL_BLOCK_ERRORS = "block-errors";
    public static final Set<String> STATISTICS_CHANNEL_TYPES = Set.of("counter", "block-errors");
}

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

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Configuration of a channel that shows when another channel was read or written.
 *
 * @author Stamate Viorel - Initial contribution
 */
@NonNullByDefault
public class TimestampConfig {
    /** Id of the channel with the value. */
    public @Nullable String channel;
    /** read-success, read-error, write-success or write-error. */
    public String event = "read-success";
}

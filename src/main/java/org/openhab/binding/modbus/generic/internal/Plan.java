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
package org.openhab.binding.modbus.generic.internal;

import static org.openhab.binding.modbus.generic.internal.GenericBindingConstants.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Spec;
import org.openhab.binding.modbus.generic.internal.GenericHandlerBase.Timestamp;
import org.openhab.core.thing.ChannelUID;

/**
 * A complete set of resolved channels and active polls. It is replaced as a whole on every re-plan and takes over
 * the polls of the blocks that did not change.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
final class Plan {
    final Map<String, ChannelInfo> channels;
    final List<Timestamp> timestamps;
    final boolean linked;
    /** The ordered specs determine the request and its consumers. Automatic block names may change on a replan. */
    final Map<List<Spec>, BlockState> blocks = new ConcurrentHashMap<>();
    /** Identity of the latest incomplete sparse read per channel, guarded by planLock. */
    final Map<ChannelUID, Object> pending = new HashMap<>();
    final List<String> configErrors;

    /**
     * @param linked whether at least one of the channels is linked
     */
    Plan(Map<String, ChannelInfo> channels, List<Timestamp> timestamps, boolean linked, List<String> configErrors) {
        this.channels = channels;
        this.timestamps = timestamps;
        this.linked = linked;
        this.configErrors = configErrors;
    }
}

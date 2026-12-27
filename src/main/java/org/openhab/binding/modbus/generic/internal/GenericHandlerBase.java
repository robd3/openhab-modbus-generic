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

import static org.openhab.binding.modbus.generic.internal.GenericBindingConstants.*;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.handler.BaseModbusThingHandler;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.library.CoreItemFactory;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * State and helpers that the polling, writing and lifecycle parts of {@link GenericDeviceHandler} share.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
abstract class GenericHandlerBase extends BaseModbusThingHandler {

    /** Failed reads in a row, of any blocks, after which a block that answered before is read to check the device. */
    static final int FAILURES_BEFORE_PROBE = 3;
    /** Collects several link changes, e.g. while a file is loaded, into one re-plan. */
    static final long REPLAN_DELAY_MS = 2000;
    static final long VERIFY_DELAY_MS = 500;
    /** Spreads the first requests of the blocks a little. */
    static final long POLL_OFFSET_MS = 50;

    static final Set<String> ITEM_TYPES = Set.of(CoreItemFactory.NUMBER, CoreItemFactory.SWITCH,
            CoreItemFactory.CONTACT, CoreItemFactory.DIMMER, CoreItemFactory.ROLLERSHUTTER, CoreItemFactory.STRING);

    enum ErrorPolicy {
        UNDEF,
        KEEPLAST
    }

    enum Event {
        READ_SUCCESS,
        READ_ERROR,
        WRITE_SUCCESS,
        WRITE_ERROR
    }

    /**
     * A linked channel that shows when something happened to another channel.
     *
     * @param source id of the other channel
     */
    record Timestamp(ChannelUID uid, String source, Event event) {
        static Timestamp of(Channel channel) {
            TimestampConfig cfg = channel.getConfiguration().as(TimestampConfig.class);
            String source = cfg.channel;
            if (source == null || source.isBlank()) {
                throw new IllegalArgumentException("channel missing");
            }
            return new Timestamp(channel.getUID(), source.trim(),
                    RegisterConfig.parseOption(Event.class, "event", cfg.event));
        }
    }

    final Logger logger = LoggerFactory.getLogger(getClass());

    final Object planLock = new Object();
    /** Current plan; null while the handler is not initialized. */
    volatile @Nullable Plan plan;
    boolean active;
    volatile DeviceConfig config = new DeviceConfig();
    volatile int slaveId;
    volatile BlockPlanner.Mode blockMode = BlockPlanner.Mode.AUTO;
    volatile ErrorPolicy errorPolicy = ErrorPolicy.UNDEF;
    @Nullable
    ScheduledFuture<?> replanJob;
    @Nullable
    ScheduledFuture<?> statisticsJob;
    final Set<ScheduledFuture<?>> verifyJobs = ConcurrentHashMap.newKeySet();
    volatile WriteQueue writeQueue = new WriteQueue();

    /** Why channels without channel type cannot be used, by channel id. */
    final Map<String, String> declarationErrors = new ConcurrentHashMap<>();
    final Set<String> splitPoints = ConcurrentHashMap.newKeySet();
    final Map<String, State> lastState = new ConcurrentHashMap<>();
    final Map<String, Long> lastStateTime = new ConcurrentHashMap<>();
    /** Values that do not match {@code expect} or {@code expectAvailable}, by channel id. */
    final Map<String, String> unexpected = new ConcurrentHashMap<>();

    /** Failed reads in a row of the whole Thing, without an answer of the device in between. */
    final AtomicInteger failuresInRow = new AtomicInteger();
    @Nullable
    BlockState probing;
    /** The device answered neither the last reads nor the read of a block that answered before. */
    volatile boolean unreachable;
    final AtomicLong reads = new AtomicLong();
    final AtomicLong readErrors = new AtomicLong();
    final AtomicLong writes = new AtomicLong();
    final AtomicLong writesSkipped = new AtomicLong();
    final AtomicLong writeErrors = new AtomicLong();

    final GenericStateDescriptionProvider stateDescriptions;

    GenericHandlerBase(Thing thing, GenericStateDescriptionProvider stateDescriptions) {
        super(thing);
        this.stateDescriptions = stateDescriptions;
    }

    static void cancel(@Nullable Future<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    State decodeOrUndef(ChannelInfo ci, int blockStart, AsyncModbusReadResult result) {
        try {
            return ChannelValues.decode(ci, blockStart, result);
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException e) {
            logger.debug("{}: cannot decode value: {}", ci.uid(), e.getMessage());
            return UnDefType.UNDEF;
        }
    }

    /** Posts a state unless it equals the last one and was posted a short time ago. */
    void publish(ChannelUID uid, State state) {
        String id = uid.getId();
        long now = System.currentTimeMillis();
        Long time = lastStateTime.get(id);
        if (state.equals(lastState.get(id)) && time != null
                && now - time < ChannelInfo.millis(config.updateUnchangedInterval)) {
            return;
        }
        lastState.put(id, state);
        lastStateTime.put(id, now);
        updateState(uid, state);
    }

    /** Updates the channels that show when this happened to a channel. */
    void stamp(ChannelInfo ci, Event event) {
        Plan p = plan;
        if (p != null) {
            p.timestamps.stream().filter(t -> t.event() == event && t.source().equals(ci.uid().getId()))
                    .forEach(t -> updateState(t.uid(), new DateTimeType()));
        }
    }

    /**
     * Refers to a translated text with one argument. Core removes brackets and quotes from the arguments and splits
     * them at every comma, without any escaping, so these characters are replaced here.
     */
    static String text(String key, @Nullable String argument) {
        String safe = String.valueOf(argument).replace('"', '\'').replace('[', '(').replace(']', ')')
                .replaceAll("\\s*,\\s*", "/");
        return "@text/" + key + " [\"" + safe + "\"]";
    }

    static boolean isStatistics(Channel channel) {
        ChannelTypeUID type = channel.getChannelTypeUID();
        return type != null && STATISTICS_CHANNEL_TYPES.contains(type.getId());
    }

    /** Re-planning reuses a channel only if its declaration is unchanged within the same initialization. */
    @Nullable
    Plan planOf(ChannelInfo ci) {
        Plan current = plan;
        return current != null && ci.equals(current.channels.get(ci.uid().getId())) ? current : null;
    }

    /** Posts the last known value again, and once more after the next poll in case it is outdated. */
    void repeatState(ChannelUID uid) {
        State state = lastState.get(uid.getId());
        if (state != null) {
            updateState(uid, state);
            lastStateTime.remove(uid.getId());
        }
    }

    int writeTries() {
        return Objects.requireNonNullElse(config.writeMaxTries, config.maxTries);
    }

    ModbusReadRequestBlueprint readRequest(ChannelInfo ci) {
        return new ModbusReadRequestBlueprint(slaveId, ChannelInfo.functionCode(ci.inputType()), ci.start(),
                ci.length(), config.maxTries);
    }
}

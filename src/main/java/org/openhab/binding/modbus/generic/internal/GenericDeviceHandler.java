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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

import javax.measure.Unit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Block;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Spec;
import org.openhab.binding.modbus.generic.internal.ValueCodec.BitField;
import org.openhab.binding.modbus.generic.internal.ValueCodec.DataType;
import org.openhab.binding.modbus.generic.internal.ValueCodec.Swap;
import org.openhab.binding.modbus.handler.BaseModbusThingHandler;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.config.core.validation.ConfigValidationException;
import org.openhab.core.io.transport.modbus.AsyncModbusFailure;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.BitArray;
import org.openhab.core.io.transport.modbus.ModbusReadFunctionCode;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.ModbusWriteCoilRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRegisterRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRequestBlueprint;
import org.openhab.core.io.transport.modbus.PollTask;
import org.openhab.core.io.transport.modbus.exception.ModbusSlaveErrorResponseException;
import org.openhab.core.items.ItemUtil;
import org.openhab.core.library.CoreItemFactory;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.StateDescriptionFragment;
import org.openhab.core.types.StateDescriptionFragmentBuilder;
import org.openhab.core.types.StateOption;
import org.openhab.core.types.UnDefType;
import org.openhab.core.types.util.UnitUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handler of a {@code modbus:generic} Thing: one Thing per device, one channel per value. The read requests are
 * planned from the linked channels with {@link BlockPlanner}; connection handling, retries and timing come from the
 * bridge of the core Modbus binding.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
public class GenericDeviceHandler extends BaseModbusThingHandler {

    /** Consecutive failures after which a block counts as not responding. */
    private static final int FAILURES_BEFORE_SPLIT = 3;
    /** Failed reads in a row, of any blocks, after which a block that answered before is read to check the device. */
    private static final int FAILURES_BEFORE_PROBE = 3;
    /** Collects several link changes, e.g. while a file is loaded, into one re-plan. */
    private static final long REPLAN_DELAY_MS = 2000;
    private static final long VERIFY_DELAY_MS = 500;
    private static final long MIN_INTERVAL_MS = 10;
    /** Spreads the first requests of the blocks a little. */
    private static final long POLL_OFFSET_MS = 50;

    private static final Set<String> ITEM_TYPES = Set.of(CoreItemFactory.NUMBER, CoreItemFactory.SWITCH,
            CoreItemFactory.CONTACT, CoreItemFactory.DIMMER, CoreItemFactory.ROLLERSHUTTER, CoreItemFactory.STRING);

    enum Kind {
        NUMBER,
        SWITCH,
        CONTACT,
        DIMMER,
        ROLLERSHUTTER,
        STRING;

        static Kind of(@Nullable ChannelTypeUID type) {
            if (type == null || !type.getId().startsWith(CHANNEL_TYPE_PREFIX)) {
                throw new IllegalArgumentException("unsupported channel type " + type);
            }
            return valueOf(type.getId().substring(CHANNEL_TYPE_PREFIX.length()).toUpperCase(Locale.ROOT));
        }
    }

    enum WriteMode {
        NEVER,
        ALWAYS,
        ON_CHANGE,
        /** Like ALWAYS, and the channel never gets a state from the device. */
        ONLY;

        static WriteMode parse(String text) {
            return RegisterConfig.parseOption(WriteMode.class, "write", text);
        }
    }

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

    /**
     * Channel configuration after validation and defaulting.
     *
     * @param start protocol address, i.e. the configured address minus {@link DeviceConfig#addressing}
     * @param length number of registers, or bits for coils and discrete inputs
     * @param bits the configured part of the value, or null for the whole value
     * @param intervalMs 0 if the channel is not polled
     */
    /**
     * @param commandType the type that commands are written to: {@code inputType}, or holding or coil for a
     *            {@code commandAddress}
     * @param commandStart the protocol address that commands are written to
     */
    record ChannelInfo(ChannelUID uid, Kind kind, RegisterConfig cfg, String inputType, int start, int length,
            DataType type, Swap swap, @Nullable BitField bits, long intervalMs, @Nullable Unit<?> unit,
            WriteMode writeMode, Map<BigDecimal, String> options, String commandType, int commandStart) {

        /** Whether commands go to another address than the one that is read. */
        boolean separateCommand() {
            return cfg.commandAddress != null;
        }

        /** The part of the registers that belongs to this channel, or null if it fills them. */
        @Nullable
        BitField ownBits() {
            BitField configured = bits;
            if (configured == null && (type == DataType.INT8 || type == DataType.UINT8)) {
                return new BitField(0, 8);
            }
            return configured;
        }
    }

    /** Poll statistics of a block; updated from Modbus callback threads. */
    private static final class BlockState {
        private final Block block;
        private @Nullable PollTask task;
        private int consecutiveFailures;
        /** The device answered the last request with "illegal data address". */
        private boolean rejected;
        /** Successful reads of the whole Thing when the current series of failures began. */
        private long readsAtFirstFailure;
        private long ok;
        private long failed;
        private String lastError = "";
        /** The Thing went OFFLINE since this block was last read. */
        private boolean stale;

        BlockState(Block block) {
            this.block = block;
        }

        synchronized void success() {
            consecutiveFailures = 0;
            rejected = false;
            stale = false;
            ok++;
        }

        synchronized void markStale() {
            stale = true;
        }

        synchronized boolean isStale() {
            return stale;
        }

        synchronized int failure(boolean illegalAddress, String error, long totalReads) {
            failed++;
            rejected = illegalAddress;
            if (!illegalAddress) {
                if (consecutiveFailures == 0) {
                    readsAtFirstFailure = totalReads;
                }
                consecutiveFailures++;
            }
            lastError = error;
            return consecutiveFailures;
        }

        /** Whether another block was read since this one started to fail, i.e. the device itself is reachable. */
        synchronized boolean othersAnswered(long totalReads) {
            return totalReads > readsAtFirstFailure;
        }

        synchronized boolean hasAnswered() {
            return ok > 0;
        }

        synchronized boolean isFailing() {
            return rejected || consecutiveFailures >= FAILURES_BEFORE_SPLIT;
        }

        synchronized @Nullable String errorSummary() {
            return failed == 0 ? null : block.name() + " " + failed + "/" + (ok + failed) + " " + lastError;
        }
    }

    /**
     * A complete set of resolved channels and active polls. It is replaced as a whole on every re-plan and takes over
     * the polls of the blocks that did not change.
     */
    private static final class Plan {
        private final Map<String, ChannelInfo> channels;
        private final List<Timestamp> timestamps;
        private final boolean linked;
        private final Map<Block, BlockState> blocks = new ConcurrentHashMap<>();
        private final List<String> configErrors;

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

    private final Logger logger = LoggerFactory.getLogger(GenericDeviceHandler.class);

    private final Object planLock = new Object();
    /** Current plan; null while the handler is not initialized. */
    private volatile @Nullable Plan plan;
    private boolean active;
    private volatile DeviceConfig config = new DeviceConfig();
    private volatile int slaveId;
    private volatile BlockPlanner.Mode blockMode = BlockPlanner.Mode.AUTO;
    private volatile ErrorPolicy errorPolicy = ErrorPolicy.UNDEF;
    private @Nullable ScheduledFuture<?> replanJob;
    private @Nullable ScheduledFuture<?> statisticsJob;
    private final Set<ScheduledFuture<?>> verifyJobs = ConcurrentHashMap.newKeySet();
    private volatile WriteQueue writeQueue = new WriteQueue();

    /** Why channels without channel type cannot be used, by channel id. */
    private final Map<String, String> declarationErrors = new ConcurrentHashMap<>();
    private final Set<String> splitPoints = ConcurrentHashMap.newKeySet();
    private final Map<String, State> lastState = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStateTime = new ConcurrentHashMap<>();
    /** Values that do not match {@code expect} or {@code expectAvailable}, by channel id. */
    private final Map<String, String> unexpected = new ConcurrentHashMap<>();

    /** Failed reads in a row of the whole Thing, without an answer of the device in between. */
    private final AtomicInteger failuresInRow = new AtomicInteger();
    private final AtomicBoolean probing = new AtomicBoolean();
    /** The device answered neither the last reads nor the read of a block that answered before. */
    private volatile boolean unreachable;
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong readErrors = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong writesSkipped = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();

    private final @Nullable GenericStateDescriptionProvider stateDescriptions;

    public GenericDeviceHandler(Thing thing) {
        this(thing, null);
    }

    public GenericDeviceHandler(Thing thing, @Nullable GenericStateDescriptionProvider stateDescriptions) {
        super(thing);
        this.stateDescriptions = stateDescriptions;
    }

    @Override
    public void modbusInitialize() {
        DeviceConfig cfg = getConfigAs(DeviceConfig.class);
        config = cfg;
        Integer slave = cfg.slave;
        try {
            slaveId = slave != null ? slave : getSlaveId();
        } catch (IllegalStateException e) {
            logger.debug("{}: no unit id: {}", thing.getUID(), e.getMessage());
            updateStatus(ThingStatusDetail.BRIDGE_OFFLINE);
            return;
        }
        try {
            blockMode = RegisterConfig.parseOption(BlockPlanner.Mode.class, "blocks", cfg.blocks);
            errorPolicy = RegisterConfig.parseOption(ErrorPolicy.class, "errorPolicy", cfg.errorPolicy);
            Swap.parse(cfg.swap);
        } catch (IllegalArgumentException e) {
            updateStatus(ThingStatusDetail.CONFIGURATION_ERROR, text("offline.invalid-option", e.getMessage()));
            return;
        }
        Bridge bridge = getBridge();
        if (bridge != null && bridge.getStatus() != ThingStatus.ONLINE) {
            // there is no connection to register the polls with; bridgeStatusChanged initializes again
            updateStatus(ThingStatusDetail.BRIDGE_OFFLINE);
            return;
        }
        splitPoints.clear();
        String stored = thing.getProperties().get(PROPERTY_SPLIT_POINTS);
        if (stored != null) {
            Arrays.stream(stored.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(splitPoints::add);
        }
        applyItemTypes();
        writeQueue = new WriteQueue();
        updateStatus(ThingStatus.UNKNOWN);
        synchronized (planLock) {
            active = true;
            statisticsJob = scheduler.scheduleWithFixedDelay(this::publishStatistics, 1, 1, TimeUnit.MINUTES);
        }
        replan();
    }

    /**
     * Gives number channels the item type of their unit, e.g. {@code Number:Power}. For a plain {@code Number} core
     * strips the unit of a command, so that 2.5 kW would arrive here as 2.5. Channels that a file declares with an item
     * type instead of a channel type get the matching channel type, so that the UI knows their parameters.
     */
    private void applyItemTypes() {
        declarationErrors.clear();
        List<Channel> channels = new ArrayList<>();
        for (Channel channel : thing.getChannels()) {
            try {
                channels.add(withItemType(channel.getChannelTypeUID() == null ? withChannelType(channel) : channel));
            } catch (IllegalArgumentException e) {
                declarationErrors.put(channel.getUID().getId(), String.valueOf(e.getMessage()));
                channels.add(channel);
            }
        }
        if (!channels.equals(thing.getChannels())) {
            updateThing(editThing().withChannels(channels).build());
        }
    }

    /**
     * Core has not checked the parameters of a channel without channel type, and it rejects an update of the Thing if
     * one of its channels is invalid. So this is done here for each channel.
     *
     * @throws IllegalArgumentException if the item type or a parameter is invalid
     */
    private Channel withChannelType(Channel channel) {
        String itemType = channel.getAcceptedItemType();
        String mainType = itemType != null ? ItemUtil.getMainItemType(itemType) : null;
        if (itemType == null || mainType == null || !ITEM_TYPES.contains(mainType)) {
            throw new IllegalArgumentException("unsupported item type " + itemType);
        }
        Configuration parameters = new Configuration(channel.getConfiguration());
        for (String text : List.of("nanValue", "block", "expect", "options")) {
            if (parameters.get(text) instanceof BigDecimal number) {
                parameters.put(text, number.toPlainString());
            }
        }
        Channel typed = ChannelBuilder.create(channel).withConfiguration(parameters)
                .withType(new ChannelTypeUID(BINDING_ID, CHANNEL_TYPE_PREFIX + mainType.toLowerCase(Locale.ROOT)))
                .build();
        ThingHandlerCallback callback = getCallback();
        if (callback != null) {
            try {
                callback.validateConfigurationParameters(typed, parameters.getProperties());
            } catch (ConfigValidationException e) {
                throw new IllegalArgumentException(e.getValidationMessages().toString(), e);
            }
        }
        if (itemType.contains(":") && !itemType.equals(numberItemType(typed))) {
            throw new IllegalArgumentException("unitOfMeasurement does not match item type " + itemType);
        }
        return typed;
    }

    private static Channel withItemType(Channel channel) {
        ChannelTypeUID type = channel.getChannelTypeUID();
        if (type == null || !CHANNEL_TYPE_NUMBER.equals(type.getId())) {
            return channel;
        }
        String itemType = numberItemType(channel);
        return itemType.equals(channel.getAcceptedItemType()) ? channel
                : ChannelBuilder.create(channel).withAcceptedItemType(itemType).build();
    }

    private static String numberItemType(Channel channel) {
        String unitText = channel.getConfiguration().as(RegisterConfig.class).unitOfMeasurement;
        Unit<?> unit = unitText != null ? UnitUtils.parseUnit(unitText.trim()) : null;
        String dimension = unit != null ? UnitUtils.getDimensionName(unit) : null;
        return dimension != null ? CoreItemFactory.NUMBER + ":" + dimension : CoreItemFactory.NUMBER;
    }

    /** The polls belong to the bridge's connection, so they are registered again when the bridge returns. */
    @Override
    public void bridgeStatusChanged(ThingStatusInfo bridgeStatusInfo) {
        if (bridgeStatusInfo.getStatus() == ThingStatus.ONLINE) {
            dispose();
            initialize();
        } else {
            updateStatus(ThingStatusDetail.BRIDGE_OFFLINE);
        }
    }

    @Override
    public void dispose() {
        synchronized (planLock) {
            active = false;
            plan = null;
            cancel(replanJob);
            cancel(statisticsJob);
            replanJob = null;
            statisticsJob = null;
            verifyJobs.forEach(f -> f.cancel(false));
            verifyJobs.clear();
        }
        writeQueue.close();
        GenericStateDescriptionProvider descriptions = stateDescriptions;
        if (descriptions != null) {
            descriptions.removeThing(thing.getUID());
        }
        lastState.clear();
        lastStateTime.clear();
        unexpected.clear();
        failuresInRow.set(0);
        probing.set(false);
        unreachable = false;
        try {
            // unregisters all polls registered through this handler
            super.dispose();
        } catch (IllegalStateException e) {
            logger.debug("{}: bridge already gone while disposing: {}", thing.getUID(), e.getMessage());
        }
    }

    private static void cancel(@Nullable Future<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    @Override
    public void channelLinked(ChannelUID channelUID) {
        scheduleReplan(REPLAN_DELAY_MS);
    }

    @Override
    public void channelUnlinked(ChannelUID channelUID) {
        if (!isLinked(channelUID)) {
            lastState.remove(channelUID.getId());
            lastStateTime.remove(channelUID.getId());
        }
        scheduleReplan(REPLAN_DELAY_MS);
    }

    private void scheduleReplan(long delayMs) {
        synchronized (planLock) {
            if (!active) {
                return;
            }
            cancel(replanJob);
            replanJob = scheduler.schedule(this::replan, delayMs, TimeUnit.MILLISECONDS);
        }
    }

    // ---------------------------------------------------------------- planning

    /**
     * Resolves all channels, plans the blocks for the linked ones and registers one poll per block. Polls of blocks
     * that did not change go on, because saving an items file reports every link as new. Invalid channels are skipped
     * and reported in the Thing status.
     */
    private void replan() {
        DeviceConfig cfg = config;
        Plan newPlan;
        List<Block> blocks;
        synchronized (planLock) {
            if (!active) {
                return;
            }
            Map<String, ChannelInfo> channels = new HashMap<>();
            List<Timestamp> timestamps = new ArrayList<>();
            List<String> errors = new ArrayList<>();
            for (Channel ch : thing.getChannels()) {
                if (isStatistics(ch)) {
                    continue;
                }
                String id = ch.getUID().getId();
                String declarationError = declarationErrors.get(id);
                if (declarationError != null) {
                    errors.add(id + ": " + declarationError);
                    continue;
                }
                try {
                    ChannelTypeUID type = ch.getChannelTypeUID();
                    if (type != null && CHANNEL_TYPE_TIMESTAMP.equals(type.getId())) {
                        timestamps.add(Timestamp.of(ch));
                    } else {
                        channels.put(id, resolve(ch, cfg));
                    }
                } catch (IllegalArgumentException e) {
                    errors.add(id + ": " + e.getMessage());
                }
            }
            timestamps.stream().filter(t -> !channels.containsKey(t.source()))
                    .forEach(t -> errors.add(t.uid().getId() + ": no channel " + t.source()));
            timestamps.removeIf(t -> !channels.containsKey(t.source()) || !isLinked(t.uid()));
            Set<String> wanted = channels.values().stream().map(ChannelInfo::uid).filter(this::isLinked)
                    .map(ChannelUID::getId).collect(Collectors.toCollection(HashSet::new));
            // a channel is also polled to show when it was read
            timestamps.stream().filter(t -> t.event() == Event.READ_SUCCESS || t.event() == Event.READ_ERROR)
                    .map(Timestamp::source).forEach(wanted::add);
            List<Spec> specs = channels.values().stream()
                    .filter(ci -> ci.intervalMs() > 0 && wanted.contains(ci.uid().getId()))
                    .map(ci -> new Spec(ci.uid().getId(), ci.inputType(), ci.start(), ci.length(), ci.intervalMs(),
                            ci.cfg().block))
                    .toList();
            blocks = BlockPlanner.plan(specs, blockMode, cfg.maxBlockRegisters, cfg.maxGap,
                    cfg.adaptive ? Set.copyOf(splitPoints) : Set.of());
            newPlan = new Plan(Map.copyOf(channels), List.copyOf(timestamps), !wanted.isEmpty(), List.copyOf(errors));
            Plan old = plan;
            Map<Block, BlockState> obsolete = old != null ? new HashMap<>(old.blocks) : new HashMap<>();
            List<BlockState> added = new ArrayList<>();
            for (Block b : blocks) {
                BlockState bs = obsolete.remove(b);
                if (bs == null) {
                    bs = new BlockState(b);
                    added.add(bs);
                }
                newPlan.blocks.put(b, bs);
            }
            // results of the obsolete polls are ignored from here on, and those of the new ones find their block
            plan = newPlan;
            unexpected.keySet().retainAll(newPlan.channels.keySet());
            for (BlockState bs : obsolete.values()) {
                PollTask task = bs.task;
                if (task != null) {
                    unregisterRegularPoll(task);
                }
            }
            // without a delay, core can run a poll before it is registered and then drops it
            long offset = POLL_OFFSET_MS;
            for (BlockState bs : added) {
                Block b = bs.block;
                ModbusReadRequestBlueprint req = new ModbusReadRequestBlueprint(slaveId, functionCode(b.inputType()),
                        b.start(), b.length(), cfg.maxTries);
                bs.task = registerRegularPoll(req, b.intervalMs(), offset, r -> onRead(bs, r), f -> onFailure(bs, f));
                offset += POLL_OFFSET_MS;
            }
        }
        if (!newPlan.configErrors.isEmpty()) {
            logger.debug("{}: ignoring invalid channels: {}", thing.getUID(), newPlan.configErrors);
        }
        logger.debug("{}: {} blocks: {}", thing.getUID(), blocks.size(), blocks);
        GenericStateDescriptionProvider descriptions = stateDescriptions;
        if (descriptions != null) {
            descriptions.removeThing(thing.getUID());
            newPlan.channels.values()
                    .forEach(ci -> descriptions.set(ci.uid(), stateDescription(ci.cfg(), ci.options())));
        }
        // a new or edited item has no value yet, although the channel may be polled for a long time
        newPlan.channels.values().forEach(ci -> repeatState(ci.uid()));
        // channels that are not polled get their first value
        for (ChannelInfo ci : newPlan.channels.values()) {
            if (ci.intervalMs() == 0 && isLinked(ci.uid()) && !lastState.containsKey(ci.uid().getId())) {
                refresh(newPlan, ci);
            }
        }
        updateProperty(PROPERTY_BLOCKS, blocks.stream().map(Block::toString).collect(Collectors.joining("; ")));
        updateProperty(PROPERTY_REQUESTS_PER_MINUTE,
                String.format(Locale.ROOT, "%.1f", blocks.stream().mapToDouble(b -> 60_000.0 / b.intervalMs()).sum()));
        updateOverallStatus(newPlan);
    }

    /**
     * Validates a channel configuration and fills in the Thing defaults.
     *
     * @throws IllegalArgumentException if the configuration is invalid
     */
    static ChannelInfo resolve(Channel ch, DeviceConfig cfg) {
        RegisterConfig rc = ch.getConfiguration().as(RegisterConfig.class);
        Kind kind = Kind.of(ch.getChannelTypeUID());
        Integer address = rc.address;
        if (address == null) {
            throw new IllegalArgumentException("address missing");
        }
        String inputType = rc.inputType.trim().toLowerCase(Locale.ROOT);
        functionCode(inputType);
        int start = address - cfg.addressing;
        if (start < 0) {
            throw new IllegalArgumentException("address below " + cfg.addressing);
        }
        DataType type = DataType.parse(rc.dataType);
        int length = BlockPlanner.isBitType(inputType) ? 1 : ValueCodec.registerCount(type, rc.count);
        String swap = rc.swap;
        BigDecimal interval = rc.scanInterval;
        long intervalMs = millis(interval != null ? interval : cfg.scanInterval);
        if (intervalMs < MIN_INTERVAL_MS && (interval != null ? interval : cfg.scanInterval).signum() != 0) {
            throw new IllegalArgumentException("scanInterval must be 0 or at least 0.01");
        }
        WriteMode writeMode = WriteMode.parse(rc.write);
        Unit<?> unit = null;
        String unitText = rc.unitOfMeasurement;
        if (unitText != null && !unitText.isBlank()) {
            unit = UnitUtils.parseUnit(unitText.trim());
            if (unit == null) {
                throw new IllegalArgumentException("unknown unit " + unitText);
            }
        }
        Integer factor = rc.registerFactor;
        if (factor != null) {
            if (type != DataType.UINT32 && type != DataType.UINT64) {
                throw new IllegalArgumentException("registerFactor needs dataType uint32 or uint64");
            }
            if (factor < 2 || factor > 0x10000 || rc.bit != null) {
                throw new IllegalArgumentException("registerFactor must be 2 to 65536, without bit");
            }
        }
        BigDecimal step = rc.step;
        if (step != null && step.signum() <= 0) {
            throw new IllegalArgumentException("step must be above 0");
        }
        BigDecimal min = rc.minValue;
        BigDecimal max = rc.maxValue;
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new IllegalArgumentException("minValue is above maxValue");
        }
        Integer commandAddress = rc.commandAddress;
        String commandType = inputType;
        int commandStart = start;
        if (commandAddress != null) {
            commandStart = commandAddress - cfg.addressing;
            if (commandStart < 0) {
                throw new IllegalArgumentException("commandAddress below " + cfg.addressing);
            }
            if (writeMode == WriteMode.NEVER) {
                throw new IllegalArgumentException("commandAddress needs write");
            }
            commandType = BlockPlanner.isBitType(inputType) ? "coil" : "holding";
        }
        return new ChannelInfo(ch.getUID(), kind, rc, inputType, start, length, type,
                Swap.parse(swap != null && !swap.isBlank() ? swap : cfg.swap),
                BlockPlanner.isBitType(inputType) ? null : bitField(rc, type),
                writeMode == WriteMode.ONLY ? 0 : intervalMs, unit, writeMode, parseOptions(rc.options), commandType,
                commandStart);
    }

    private static long millis(BigDecimal seconds) {
        return seconds.movePointRight(3).longValue();
    }

    private static @Nullable BitField bitField(RegisterConfig rc, DataType type) {
        Integer bit = rc.bit;
        if (bit == null) {
            if (rc.bitLength != 1) {
                throw new IllegalArgumentException("bitLength needs bit");
            }
            return null;
        }
        if (type.addressableBits() == 0) {
            throw new IllegalArgumentException("bit needs an integer dataType");
        }
        if (bit < 0 || rc.bitLength < 1 || bit + rc.bitLength > type.addressableBits()) {
            throw new IllegalArgumentException(
                    "bit " + bit + " with bitLength " + rc.bitLength + " is outside of " + rc.dataType);
        }
        return new BitField(bit, rc.bitLength);
    }

    static ModbusReadFunctionCode functionCode(String inputType) {
        return switch (inputType) {
            case "holding" -> ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS;
            case "input" -> ModbusReadFunctionCode.READ_INPUT_REGISTERS;
            case "coil" -> ModbusReadFunctionCode.READ_COILS;
            case "discrete_input" -> ModbusReadFunctionCode.READ_INPUT_DISCRETES;
            default -> throw new IllegalArgumentException("unknown inputType " + inputType);
        };
    }

    /** Whether the plan was not replaced since a callback captured it. */
    private boolean isCurrent(Plan p) {
        return p.equals(plan);
    }

    /** Returns the plan if it still contains the poll of a callback. */
    private @Nullable Plan planOf(BlockState bs) {
        Plan p = plan;
        return p != null && bs.equals(p.blocks.get(bs.block)) ? p : null;
    }

    // ---------------------------------------------------------------- reading

    private void onRead(BlockState bs, AsyncModbusReadResult result) {
        Plan p = planOf(bs);
        if (p == null) {
            return;
        }
        Block b = bs.block;
        reads.incrementAndGet();
        deviceAnswered();
        bs.success();
        for (Spec s : b.specs()) {
            ChannelInfo ci = p.channels.get(s.id());
            if (ci != null) {
                State state = decodeOrUndef(ci, b.start(), result);
                publish(ci.uid(), state);
                checkExpected(ci, state);
                stamp(ci, Event.READ_SUCCESS);
            }
        }
        updateOverallStatus(p);
    }

    private State decodeOrUndef(ChannelInfo ci, int blockStart, AsyncModbusReadResult result) {
        try {
            return decode(ci, blockStart, result);
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException e) {
            logger.debug("{}: cannot decode value: {}", ci.uid(), e.getMessage());
            return UnDefType.UNDEF;
        }
    }

    /**
     * Extracts one channel's value from a read result and converts it into a state.
     *
     * @param blockStart start address of the request, to find the channel's offset in the result
     */
    State decode(ChannelInfo ci, int blockStart, AsyncModbusReadResult result) {
        RegisterConfig rc = ci.cfg();
        BigDecimal rawValue;
        BitArray coils = result.getBits().orElse(null);
        if (coils != null) {
            rawValue = coils.getBit(ci.start() - blockStart) ? BigDecimal.ONE : BigDecimal.ZERO;
        } else {
            byte[] b = valueBytes(ci, blockStart, result);
            String nan = rc.nanValue;
            if (nan != null && !nan.isBlank() && isNan(b, ci.ownBits(), nan.split(","))) {
                return UnDefType.UNDEF;
            }
            if (ci.type() == DataType.STRING) {
                return new StringType(ValueCodec.decodeString(b));
            }
            BitField bits = ci.bits();
            Integer factor = rc.registerFactor;
            rawValue = bits != null ? new BigDecimal(ValueCodec.decodeBits(b, bits))
                    : factor != null ? ValueCodec.decodeWithFactor(b, factor) : ValueCodec.decodeRaw(b, ci.type());
        }
        BigDecimal value = ValueCodec.scale(rawValue, rc.scale, rc.offset, rc.precision);
        Unit<?> unit = ci.unit();
        return switch (ci.kind()) {
            case SWITCH -> OnOffType.from(isOn(rc, rawValue));
            case CONTACT -> isOn(rc, rawValue) ? OpenClosedType.OPEN : OpenClosedType.CLOSED;
            case DIMMER, ROLLERSHUTTER -> new PercentType(value);
            case STRING -> new StringType(value.toPlainString());
            case NUMBER -> unit != null ? new QuantityType<>(value, unit) : new DecimalType(value);
        };
    }

    private static boolean isOn(RegisterConfig rc, BigDecimal rawValue) {
        BigDecimal on = rc.stateOn;
        // with a commandAddress, commandOn and commandOff are values of another register
        if (on == null && rc.commandAddress == null && (rc.commandOn != null || rc.commandOff != null)) {
            on = Objects.requireNonNullElse(rc.commandOn, BigDecimal.ONE);
        }
        return on != null ? rawValue.compareTo(on) == 0 : rawValue.signum() != 0;
    }

    /**
     * Compares one value of {@code nanValue} with the part of the registers that the channel uses. A value that does
     * not fit into that part, e.g. {@code 0x8000} for a single bit, is compared with all registers of the channel
     * instead, because devices mark a register that has no value as a whole.
     */
    private static boolean isNan(byte[] b, @Nullable BitField part, String[] nans) {
        for (String nan : nans) {
            if (!nan.isBlank() && isNan(b, part, nan)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNan(byte[] b, @Nullable BitField part, String nan) {
        BitField whole = new BitField(0, b.length * 8);
        BitField used = part != null ? part : whole;
        BigInteger expected = ValueCodec.parseNan(nan, used.length());
        if (expected.bitLength() > used.length()) {
            used = whole;
            expected = ValueCodec.parseNan(nan, whole.length());
        }
        return ValueCodec.decodeBits(b, used).equals(expected);
    }

    /** Cuts the registers of a channel out of a read result, in big-endian order. */
    private static byte[] valueBytes(ChannelInfo ci, int resultStart, AsyncModbusReadResult result) {
        ModbusRegisterArray regs = result.getRegisters()
                .orElseThrow(() -> new IllegalArgumentException("result without registers"));
        int off = ci.start() - resultStart;
        return ValueCodec.applySwap(Arrays.copyOfRange(regs.getBytes(), off * 2, (off + ci.length()) * 2), ci.swap());
    }

    /** Posts a state unless it equals the last one and was posted a short time ago. */
    private void publish(ChannelUID uid, State state) {
        String id = uid.getId();
        long now = System.currentTimeMillis();
        Long time = lastStateTime.get(id);
        if (state.equals(lastState.get(id)) && time != null && now - time < millis(config.updateUnchangedInterval)) {
            return;
        }
        lastState.put(id, state);
        lastStateTime.put(id, now);
        updateState(uid, state);
    }

    /** Updates the channels that show when this happened to a channel. */
    private void stamp(ChannelInfo ci, Event event) {
        Plan p = plan;
        if (p != null) {
            p.timestamps.stream().filter(t -> t.event() == event && t.source().equals(ci.uid().getId()))
                    .forEach(t -> updateState(t.uid(), new DateTimeType()));
        }
    }

    /**
     * An exception response "illegal data address" means that the block covers registers the device does not
     * have, so it is split at once. Other failures split after {@link #FAILURES_BEFORE_SPLIT} in a row, but only while
     * the device answers: split points are kept, and a device that is switched off would otherwise end up with one
     * request per channel. A block with a single channel cannot be split; its channel becomes UNDEF instead, unless
     * {@link DeviceConfig#errorPolicy} keeps the last value.
     */
    private void onFailure(BlockState bs, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        Plan p = planOf(bs);
        if (p == null) {
            return;
        }
        Block b = bs.block;
        readErrors.incrementAndGet();
        Exception cause = failure.getCause();
        boolean errorResponse = cause instanceof ModbusSlaveErrorResponseException e && !isGatewayError(e);
        boolean illegalAddress = cause instanceof ModbusSlaveErrorResponseException e
                && e.getExceptionCode() == ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS;
        int consecutive = bs.failure(illegalAddress, cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                reads.get());
        if (answeredWithError(cause)) {
            deviceAnswered();
        } else {
            countFailure(p, bs);
        }
        logger.debug("{}: reading {} failed: {}", thing.getUID(), b, cause.getMessage());
        b.specs().stream().map(s -> p.channels.get(s.id())).filter(Objects::nonNull)
                .forEach(ci -> stamp(ci, Event.READ_ERROR));
        boolean failing = illegalAddress || consecutive >= FAILURES_BEFORE_SPLIT;
        boolean deviceAnswers = errorResponse || bs.othersAnswered(reads.get());
        if (failing && deviceAnswers && config.adaptive) {
            String key = BlockPlanner.splitPointFor(b);
            if (key != null && splitPoints.add(key)) {
                logger.debug("{}: splitting {} at {}", thing.getUID(), b.name(), key);
                updateProperty(PROPERTY_SPLIT_POINTS, String.join(",", new LinkedHashSet<>(splitPoints)));
                scheduleReplan(0);
                return;
            }
        }
        if (failing && errorPolicy == ErrorPolicy.UNDEF) {
            for (Spec s : b.specs()) {
                ChannelInfo ci = p.channels.get(s.id());
                if (ci != null) {
                    publish(ci.uid(), UnDefType.UNDEF);
                }
            }
        }
        updateOverallStatus(p);
    }

    /** A gateway answers with these codes in place of a device that it cannot reach. */
    private static boolean isGatewayError(ModbusSlaveErrorResponseException e) {
        return e.getExceptionCode() == ModbusSlaveErrorResponseException.GATEWAY_PATH_UNVAVAILABLE
                || e.getExceptionCode() == ModbusSlaveErrorResponseException.GATEWAY_TARGET_DEVICE_FAILED_TO_RESPOND;
    }

    /** Whether the device itself answered, with an exception code, and not a gateway in its place. */
    private static boolean answeredWithError(Exception cause) {
        return cause instanceof ModbusSlaveErrorResponseException e && !isGatewayError(e);
    }

    private void deviceAnswered() {
        failuresInRow.set(0);
        unreachable = false;
    }

    /**
     * Counts a read without answer. Blocks that never answered do not count once another block has answered, because
     * some devices stay silent for registers that they do not have. After {@value #FAILURES_BEFORE_PROBE} failures in a
     * row, the smallest block that answered before is read: if it fails too, the device is unreachable, otherwise only
     * some blocks fail. If no block has answered yet, the device is unreachable at once.
     */
    private void countFailure(Plan p, BlockState bs) {
        boolean anyAnswered = p.blocks.values().stream().anyMatch(BlockState::hasAnswered);
        if (anyAnswered && !bs.hasAnswered()) {
            return;
        }
        if (failuresInRow.incrementAndGet() < FAILURES_BEFORE_PROBE || unreachable) {
            return;
        }
        BlockState probe = p.blocks.values().stream().filter(BlockState::hasAnswered)
                .min(Comparator.comparingInt(other -> other.block.length())).orElse(null);
        if (probe == null) {
            unreachable = true;
            return;
        }
        if (!probing.compareAndSet(false, true)) {
            return;
        }
        Block b = probe.block;
        logger.debug("{}: {} reads failed in a row, checking the device with {}", thing.getUID(), failuresInRow.get(),
                b);
        submitOneTimePoll(new ModbusReadRequestBlueprint(slaveId, functionCode(b.inputType()), b.start(), b.length(),
                config.maxTries), r -> {
                    probing.set(false);
                    onRead(probe, r);
                }, f -> {
                    probing.set(false);
                    if (!isCurrent(p)) {
                        return;
                    }
                    readErrors.incrementAndGet();
                    if (answeredWithError(f.getCause())) {
                        deviceAnswered();
                    } else if (failuresInRow.get() > 0) {
                        unreachable = true;
                    }
                    updateOverallStatus(p);
                });
    }

    /**
     * ONLINE if all blocks answer, OFFLINE if none does, ONLINE with a description if some fail. The status is kept
     * until the first block of the plan has answered or failed.
     */
    private void updateOverallStatus(Plan p) {
        if (!isCurrent(p)) {
            return;
        }
        String configText = p.configErrors.isEmpty() ? null
                : text("status.invalid-channels", String.join("; ", p.configErrors));
        long failing = p.blocks.values().stream().filter(BlockState::isFailing).count();
        ThingStatusInfo current = thing.getStatusInfo();
        ThingStatus status = ThingStatus.ONLINE;
        ThingStatusDetail detail = ThingStatusDetail.NONE;
        String description;
        if (p.channels.isEmpty() && configText != null) {
            status = ThingStatus.OFFLINE;
            detail = ThingStatusDetail.CONFIGURATION_ERROR;
            description = configText;
        } else if (p.blocks.isEmpty()) {
            description = configText != null || p.linked ? configText : "@text/status.no-linked-channels";
        } else if (unreachable) {
            status = ThingStatus.OFFLINE;
            detail = ThingStatusDetail.COMMUNICATION_ERROR;
            description = "@text/offline.no-answer";
        } else if (failing == 0) {
            if (p.blocks.values().stream().noneMatch(BlockState::hasAnswered)) {
                if (current.getStatus() == ThingStatus.OFFLINE) {
                    return;
                }
                status = current.getStatus();
            }
            description = withUnexpected(configText);
        } else if (failing == p.blocks.size()) {
            status = ThingStatus.OFFLINE;
            detail = ThingStatusDetail.COMMUNICATION_ERROR;
            description = "@text/offline.no-answer";
        } else {
            description = "@text/status.blocks-failing [\"" + failing + "\", \"" + p.blocks.size() + "\"]";
        }
        if (current.getStatus() != status || current.getStatusDetail() != detail
                || !Objects.equals(current.getDescription(), description)) {
            if (detail == ThingStatusDetail.NONE) {
                updateStatus(status, description);
            } else {
                updateStatus(detail, description);
            }
        }
        boolean wasLost = current.getStatus() == ThingStatus.OFFLINE
                && current.getStatusDetail() == ThingStatusDetail.COMMUNICATION_ERROR;
        if (detail == ThingStatusDetail.COMMUNICATION_ERROR && !wasLost) {
            deviceLost(p);
        } else if (status == ThingStatus.ONLINE && wasLost) {
            deviceBack(p);
        }
    }

    /**
     * The device stopped answering: with {@code errorPolicy: undef} all polled channels become UNDEF, also those of
     * blocks that are read rarely and have not failed yet.
     */
    private void deviceLost(Plan p) {
        for (BlockState bs : p.blocks.values()) {
            bs.markStale();
            if (errorPolicy == ErrorPolicy.UNDEF) {
                for (Spec s : bs.block.specs()) {
                    ChannelInfo ci = p.channels.get(s.id());
                    if (ci != null) {
                        publish(ci.uid(), UnDefType.UNDEF);
                    }
                }
            }
        }
    }

    /** The device answers again: reads the blocks at once that were not read since, instead of at their interval. */
    private void deviceBack(Plan p) {
        for (BlockState bs : p.blocks.values()) {
            if (bs.isStale()) {
                Block b = bs.block;
                submitOneTimePoll(new ModbusReadRequestBlueprint(slaveId, functionCode(b.inputType()), b.start(),
                        b.length(), config.maxTries), r -> onRead(bs, r), f -> onFailure(bs, f));
            }
        }
    }

    /**
     * Remembers whether a value fits the {@code expect} and {@code expectAvailable} parameters of its channel. They let
     * a device template tell that it was made for another model.
     */
    private void checkExpected(ChannelInfo ci, State state) {
        RegisterConfig rc = ci.cfg();
        String id = ci.uid().getId();
        String expect = rc.expect;
        String problem = null;
        if (state instanceof UnDefType) {
            if (rc.expectAvailable) {
                problem = id + ": no value";
            }
        } else if (expect != null && !expect.isBlank() && !matches(expect, state)) {
            problem = id + ": " + plain(state) + " not in " + expect.trim();
        }
        if (problem == null) {
            unexpected.remove(id);
        } else if (!problem.equals(unexpected.put(id, problem))) {
            logger.warn("{}: the device template may not fit, {}", thing.getUID(), problem);
        }
    }

    private static boolean matches(String expect, State state) {
        String value = plain(state);
        for (String option : expect.split(",")) {
            String o = option.trim();
            try {
                if (new BigDecimal(o).compareTo(new BigDecimal(value)) == 0) {
                    return true;
                }
            } catch (NumberFormatException e) {
                if (o.equalsIgnoreCase(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The value without unit, in the unit of the channel. */
    private static String plain(State state) {
        if (state instanceof QuantityType<?> quantity) {
            return quantity.toBigDecimal().toPlainString();
        }
        if (state instanceof DecimalType decimal) {
            return decimal.toBigDecimal().toPlainString();
        }
        return state.toString();
    }

    private @Nullable String withUnexpected(@Nullable String configText) {
        if (unexpected.isEmpty()) {
            return configText;
        }
        // invalid channels matter more, and one status text can refer to only one translation
        return configText != null ? configText
                : text("status.unexpected-values",
                        unexpected.values().stream().sorted().collect(Collectors.joining("; ")));
    }

    /** Refers to a translated text with one argument. */
    private static String text(String key, @Nullable String argument) {
        return "@text/" + key + " [\"" + String.valueOf(argument).replace('"', '\'') + "\"]";
    }

    private void publishStatistics() {
        Plan p = plan;
        if (p == null) {
            return;
        }
        updateState(CHANNEL_READS, new DecimalType(reads.get()));
        updateState(CHANNEL_READ_ERRORS, new DecimalType(readErrors.get()));
        updateState(CHANNEL_WRITES, new DecimalType(writes.get()));
        updateState(CHANNEL_WRITES_SKIPPED, new DecimalType(writesSkipped.get()));
        updateState(CHANNEL_WRITE_ERRORS, new DecimalType(writeErrors.get()));
        updateState(CHANNEL_BLOCK_ERRORS, new StringType(p.blocks.values().stream().map(BlockState::errorSummary)
                .filter(Objects::nonNull).collect(Collectors.joining("; "))));
    }

    private static boolean isStatistics(Channel channel) {
        ChannelTypeUID type = channel.getChannelTypeUID();
        return type != null && STATISTICS_CHANNEL_TYPES.contains(type.getId());
    }

    // ---------------------------------------------------------------- writing

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        Plan p = plan;
        ChannelInfo ci = p != null ? p.channels.get(channelUID.getId()) : null;
        if (p == null || ci == null) {
            return;
        }
        if (command instanceof RefreshType) {
            refresh(p, ci);
            return;
        }
        // the item may show the command now, so the next poll has to post the value even if it did not change
        lastStateTime.remove(ci.uid().getId());
        if (ci.writeMode() == WriteMode.NEVER) {
            logger.debug("{}: channel is read-only, ignoring {}", channelUID, command);
            return;
        }
        WriteQueue queue = writeQueue;
        boolean onChange = ci.writeMode() == WriteMode.ON_CHANGE;
        try {
            if ("coil".equals(ci.commandType())) {
                boolean value = toRaw(ci, command).signum() != 0;
                ModbusWriteRequestBlueprint write = new ModbusWriteCoilRequestBlueprint(slaveId, ci.commandStart(),
                        value, config.writeMultiple, writeTries());
                queue.add(onChange
                        ? () -> readThenWrite(p, ci, queue,
                                r -> r.getBits().orElseThrow().getBit(0) == value ? null : write, write)
                        : () -> submitWrite(p, ci, queue, write));
                return;
            }
            if (!"holding".equals(ci.commandType())) {
                throw new IllegalArgumentException("only holding registers and coils are writable");
            }
            BigDecimal raw = toRaw(ci, command);
            BitField part = ci.ownBits();
            if (ci.separateCommand()) {
                // the command register is never read, so it is written as a whole, and compared with the state
                Integer factor = ci.cfg().registerFactor;
                byte[] value = factor != null ? ValueCodec.encodeWithFactor(raw, factor, ci.length())
                        : ValueCodec.encodeRaw(raw, ci.type());
                ModbusWriteRequestBlueprint write = registerWrite(ci, value);
                queue.add(onChange
                        ? () -> readThenWrite(p, ci, queue, r -> holdsCommand(ci, r, command) ? null : write, write)
                        : () -> submitWrite(p, ci, queue, write));
            } else if (part != null) {
                BigInteger content = ci.bits() != null ? ValueCodec.encodeBits(raw, part)
                        : ValueCodec.rawUnsigned(ValueCodec.encodeRaw(raw, ci.type()));
                queue.add(() -> readThenWrite(p, ci, queue, r -> {
                    byte[] current = valueBytes(ci, ci.start(), r);
                    byte[] updated = ValueCodec.replaceBits(current, part, content);
                    return onChange && Arrays.equals(current, updated) ? null : registerWrite(ci, updated);
                }, null));
            } else {
                Integer factor = ci.cfg().registerFactor;
                byte[] value = factor != null ? ValueCodec.encodeWithFactor(raw, factor, ci.length())
                        : ValueCodec.encodeRaw(raw, ci.type());
                ModbusWriteRequestBlueprint write = registerWrite(ci, value);
                queue.add(onChange
                        ? () -> readThenWrite(p, ci, queue,
                                r -> Arrays.equals(valueBytes(ci, ci.start(), r), value) ? null : write, write)
                        : () -> submitWrite(p, ci, queue, write));
            }
        } catch (IllegalArgumentException | ArithmeticException e) {
            logger.warn("{}: cannot write {}: {}", channelUID, command, e.getMessage());
            writeFailed(ci);
        }
    }

    /**
     * Reads the current content of a channel and decides what to write.
     *
     * @param decide returns the write for the content that was read, or null if the device already holds the value
     * @param ifUnreadable the write if the content cannot be read, or null if it is needed for the write
     */
    private @Nullable Future<?> readThenWrite(Plan p, ChannelInfo ci, WriteQueue queue,
            Function<AsyncModbusReadResult, @Nullable ModbusWriteRequestBlueprint> decide,
            @Nullable ModbusWriteRequestBlueprint ifUnreadable) {
        try {
            return submitOneTimePoll(readRequest(ci), r -> {
                ModbusWriteRequestBlueprint write;
                try {
                    write = decide.apply(r);
                } catch (IllegalArgumentException | NoSuchElementException | IndexOutOfBoundsException e) {
                    notWritten(ci, e);
                    queue.next();
                    return;
                }
                if (write != null) {
                    queue.proceed(() -> submitWrite(p, ci, queue, write));
                    return;
                }
                writesSkipped.incrementAndGet();
                logger.debug("{}: device already holds the value, write skipped", ci.uid());
                queue.next();
            }, f -> {
                if (ifUnreadable != null) {
                    queue.proceed(() -> submitWrite(p, ci, queue, ifUnreadable));
                    return;
                }
                notWritten(ci, f.getCause());
                queue.next();
            });
        } catch (IllegalStateException e) {
            notWritten(ci, e);
            return null;
        }
    }

    private @Nullable Future<?> submitWrite(Plan p, ChannelInfo ci, WriteQueue queue,
            ModbusWriteRequestBlueprint write) {
        try {
            return submitOneTimeWrite(write, r -> {
                writes.incrementAndGet();
                stamp(ci, Event.WRITE_SUCCESS);
                if (ci.cfg().verify) {
                    scheduleVerify(p, ci);
                }
                queue.next();
            }, f -> {
                notWritten(ci, f.getCause());
                queue.next();
            });
        } catch (IllegalStateException e) {
            // the bridge is gone
            notWritten(ci, e);
            return null;
        }
    }

    private void notWritten(ChannelInfo ci, Exception cause) {
        logger.debug("{}: not written: {}", ci.uid(), cause.getMessage());
        writeFailed(ci);
    }

    /** Takes the command back from the item by posting the last known value. */
    private void writeFailed(ChannelInfo ci) {
        writeErrors.incrementAndGet();
        stamp(ci, Event.WRITE_ERROR);
        repeatState(ci.uid());
    }

    /** Posts the last known value again, and once more after the next poll in case it is outdated. */
    private void repeatState(ChannelUID uid) {
        State state = lastState.get(uid.getId());
        if (state != null) {
            updateState(uid, state);
            lastStateTime.remove(uid.getId());
        }
    }

    private void scheduleVerify(Plan p, ChannelInfo ci) {
        synchronized (planLock) {
            if (isCurrent(p)) {
                verifyJobs.removeIf(Future::isDone);
                verifyJobs.add(scheduler.schedule(() -> refresh(p, ci), VERIFY_DELAY_MS, TimeUnit.MILLISECONDS));
            }
        }
    }

    private int writeTries() {
        return Objects.requireNonNullElse(config.writeMaxTries, config.maxTries);
    }

    /** Uses function 6 for one register and 16 for several. */
    private ModbusWriteRequestBlueprint registerWrite(ChannelInfo ci, byte[] value) {
        int[] words = ValueCodec.toRegisters(ValueCodec.applySwap(value, ci.swap()));
        return new ModbusWriteRegisterRequestBlueprint(slaveId, ci.commandStart(), new ModbusRegisterArray(words),
                words.length > 1 || config.writeMultiple, writeTries());
    }

    /** Applies unit conversion and inverse scaling. */
    private static BigDecimal toRaw(ChannelInfo ci, Command command) {
        RegisterConfig rc = ci.cfg();
        if (command instanceof OnOffType onOff) {
            boolean on = onOff == OnOffType.ON;
            BigDecimal configured = on ? rc.commandOn : rc.commandOff;
            if (configured != null) {
                return configured;
            }
            if (ci.kind() != Kind.DIMMER) {
                return on ? BigDecimal.ONE : BigDecimal.ZERO;
            }
        }
        return ValueCodec.unscale(commandValue(ci, command), rc.scale, rc.offset);
    }

    /** The value of a command in the unit of the channel, rounded to the step and checked against the limits. */
    private static BigDecimal commandValue(ChannelInfo ci, Command command) {
        RegisterConfig rc = ci.cfg();
        BigDecimal value;
        Unit<?> unit = ci.unit();
        if (command instanceof QuantityType<?> quantity) {
            value = (unit != null ? toUnit(quantity, unit) : quantity).toBigDecimal();
        } else if (command instanceof DecimalType decimal) {
            value = decimal.toBigDecimal();
        } else if (command instanceof State state && (command instanceof OnOffType || command instanceof UpDownType)
                && state.as(PercentType.class) instanceof PercentType percent) {
            value = percent.toBigDecimal();
        } else {
            throw new IllegalArgumentException("unsupported command type " + command.getClass().getSimpleName());
        }
        value = roundToStep(rc, value);
        checkLimits(rc, value);
        if (!ci.options().isEmpty() && !ci.options().containsKey(value.stripTrailingZeros())) {
            throw new IllegalArgumentException(value.toPlainString() + " is not in options");
        }
        return value;
    }

    /**
     * Whether the state that was read already shows the command, for {@code write: on-change} with a
     * {@code commandAddress}, where the raw values of state and command can differ.
     */
    private boolean holdsCommand(ChannelInfo ci, AsyncModbusReadResult result, Command command) {
        State state = decodeOrUndef(ci, ci.start(), result);
        if (command instanceof OnOffType) {
            return state.equals(command);
        }
        BigDecimal current = state instanceof QuantityType<?> quantity ? quantity.toBigDecimal()
                : state instanceof DecimalType decimal ? decimal.toBigDecimal() : null;
        return current != null && current.compareTo(commandValue(ci, command)) == 0;
    }

    /**
     * Parses {@code options}, e.g. {@code 1=Standby,3=Comfort}. A value without label is its own label.
     *
     * @return the labels by value without trailing zeros, in the configured order
     * @throws IllegalArgumentException if a value is not a number or appears twice
     */
    static Map<BigDecimal, String> parseOptions(@Nullable String options) {
        Map<BigDecimal, String> result = new LinkedHashMap<>();
        if (options == null || options.isBlank()) {
            return result;
        }
        for (String entry : options.split(",")) {
            int eq = entry.indexOf('=');
            String valueText = (eq < 0 ? entry : entry.substring(0, eq)).trim();
            BigDecimal value;
            try {
                value = new BigDecimal(valueText).stripTrailingZeros();
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("option " + entry.trim() + " does not start with a number", e);
            }
            String label = eq < 0 ? value.toPlainString() : entry.substring(eq + 1).trim();
            if (result.put(value, label.isEmpty() ? value.toPlainString() : label) != null) {
                throw new IllegalArgumentException("option " + valueText + " appears twice");
            }
        }
        return result;
    }

    /** Rounds a value to the nearest multiple of {@code step}, counted from {@code minValue} or 0. */
    static BigDecimal roundToStep(RegisterConfig rc, BigDecimal value) {
        BigDecimal step = rc.step;
        if (step == null) {
            return value;
        }
        BigDecimal base = Objects.requireNonNullElse(rc.minValue, BigDecimal.ZERO);
        BigDecimal steps = value.subtract(base).divide(step, 0, RoundingMode.HALF_UP);
        return base.add(steps.multiply(step)).stripTrailingZeros();
    }

    /** The limits and step for the UI, or null if the channel has none. */
    static @Nullable StateDescriptionFragment stateDescription(RegisterConfig rc) {
        return stateDescription(rc, Map.of());
    }

    /** The limits, step and options for the UI, or null if the channel has none. */
    static @Nullable StateDescriptionFragment stateDescription(RegisterConfig rc, Map<BigDecimal, String> options) {
        if (rc.minValue == null && rc.maxValue == null && rc.step == null && options.isEmpty()) {
            return null;
        }
        StateDescriptionFragmentBuilder builder = StateDescriptionFragmentBuilder.create();
        options.forEach((value, label) -> builder.withOption(new StateOption(value.toPlainString(), label)));
        BigDecimal min = rc.minValue;
        if (min != null) {
            builder.withMinimum(min);
        }
        BigDecimal max = rc.maxValue;
        if (max != null) {
            builder.withMaximum(max);
        }
        BigDecimal step = rc.step;
        if (step != null) {
            builder.withStep(step);
        }
        return builder.build();
    }

    /** Rejects a value outside {@code minValue} and {@code maxValue}. */
    static void checkLimits(RegisterConfig rc, BigDecimal value) {
        BigDecimal min = rc.minValue;
        BigDecimal max = rc.maxValue;
        if (min != null && value.compareTo(min) < 0) {
            throw new IllegalArgumentException(value.toPlainString() + " is below minValue " + min.toPlainString());
        }
        if (max != null && value.compareTo(max) > 0) {
            throw new IllegalArgumentException(value.toPlainString() + " is above maxValue " + max.toPlainString());
        }
    }

    @SuppressWarnings("rawtypes")
    private static QuantityType<?> toUnit(QuantityType<?> quantity, Unit<?> unit) {
        QuantityType<?> converted = quantity.toUnit((Unit) unit);
        if (converted == null) {
            throw new IllegalArgumentException("unit " + quantity.getUnit() + " is not compatible with " + unit);
        }
        return converted;
    }

    private ModbusReadRequestBlueprint readRequest(ChannelInfo ci) {
        return new ModbusReadRequestBlueprint(slaveId, functionCode(ci.inputType()), ci.start(), ci.length(),
                config.maxTries);
    }

    /** Reads one channel immediately and posts the result even if it did not change. */
    private void refresh(Plan p, ChannelInfo ci) {
        if (ci.writeMode() == WriteMode.ONLY) {
            return;
        }
        submitOneTimePoll(readRequest(ci), r -> {
            if (!isCurrent(p)) {
                return;
            }
            reads.incrementAndGet();
            deviceAnswered();
            lastStateTime.remove(ci.uid().getId());
            State state = decodeOrUndef(ci, ci.start(), r);
            publish(ci.uid(), state);
            checkExpected(ci, state);
            stamp(ci, Event.READ_SUCCESS);
            updateOverallStatus(p);
        }, f -> {
            logger.debug("{}: refresh failed: {}", ci.uid(), f.getCause().getMessage());
            if (!isCurrent(p)) {
                return;
            }
            readErrors.incrementAndGet();
            stamp(ci, Event.READ_ERROR);
            // the polls decide this for all other channels
            if (ci.intervalMs() == 0 && errorPolicy == ErrorPolicy.UNDEF) {
                publish(ci.uid(), UnDefType.UNDEF);
            }
        });
    }
}

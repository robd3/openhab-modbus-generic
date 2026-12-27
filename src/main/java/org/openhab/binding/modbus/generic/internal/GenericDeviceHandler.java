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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.measure.Unit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Block;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Spec;
import org.openhab.binding.modbus.generic.internal.ChannelInfo.WriteMode;
import org.openhab.binding.modbus.generic.internal.ValueCodec.BitField;
import org.openhab.binding.modbus.generic.internal.ValueCodec.Swap;
import org.openhab.binding.modbus.handler.BaseModbusThingHandler;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.config.core.validation.ConfigValidationException;
import org.openhab.core.io.transport.modbus.AsyncModbusFailure;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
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
import org.openhab.core.thing.binding.ThingHandlerService;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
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

    /** Failed reads in a row, of any blocks, after which a block that answered before is read to check the device. */
    private static final int FAILURES_BEFORE_PROBE = 3;
    /** Collects several link changes, e.g. while a file is loaded, into one re-plan. */
    private static final long REPLAN_DELAY_MS = 2000;
    private static final long VERIFY_DELAY_MS = 500;
    /** Spreads the first requests of the blocks a little. */
    private static final long POLL_OFFSET_MS = 50;

    private static final Set<String> ITEM_TYPES = Set.of(CoreItemFactory.NUMBER, CoreItemFactory.SWITCH,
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
    private @Nullable BlockState probing;
    /** The device answered neither the last reads nor the read of a block that answered before. */
    private volatile boolean unreachable;
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong readErrors = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong writesSkipped = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();

    private final GenericStateDescriptionProvider stateDescriptions;

    public GenericDeviceHandler(Thing thing, GenericStateDescriptionProvider stateDescriptions) {
        super(thing);
        this.stateDescriptions = stateDescriptions;
    }

    @Override
    public Collection<Class<? extends ThingHandlerService>> getServices() {
        return Set.of(GenericActions.class);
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
        updateStatus(ThingStatus.UNKNOWN);
        synchronized (planLock) {
            writeQueue = new WriteQueue();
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
                .withType(new ChannelTypeUID(BINDING_ID, mainType.toLowerCase(Locale.ROOT))).build();
        ThingHandlerCallback callback = getCallback();
        if (callback != null) {
            try {
                callback.validateConfigurationParameters(typed, parameters.getProperties());
            } catch (ConfigValidationException e) {
                throw new IllegalArgumentException(e.getValidationMessages().toString(), e);
            }
        }
        if (itemType.contains(":") && !itemType.equals(numberItemType(typed))) {
            throw new IllegalArgumentException("unit does not match item type " + itemType);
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
        String unitText = channel.getConfiguration().as(RegisterConfig.class).unit;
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
            writeQueue.close();
            probing = null;
        }
        stateDescriptions.removeThing(thing.getUID());
        lastState.clear();
        lastStateTime.clear();
        unexpected.clear();
        failuresInRow.set(0);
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
            Plan old = plan;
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
                        channels.put(id, ChannelInfo.resolve(ch, cfg, old == null ? null : old.channels.get(id)));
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
            if (old != null) {
                old.channels.forEach((id, previous) -> {
                    if (!previous.equals(channels.get(id))) {
                        lastState.remove(id);
                        lastStateTime.remove(id);
                        unexpected.remove(id);
                    }
                });
            }
            Map<List<Spec>, BlockState> obsolete = old != null ? new HashMap<>(old.blocks) : new HashMap<>();
            List<BlockState> added = new ArrayList<>();
            for (Block b : blocks) {
                BlockState bs = obsolete.remove(b.specs());
                if (bs == null) {
                    bs = new BlockState(b);
                    added.add(bs);
                } else if (!b.name().equals(bs.block.name())) {
                    bs.block = b;
                }
                newPlan.blocks.put(b.specs(), bs);
            }
            // results of the obsolete polls are ignored from here on, and those of the new ones find their block
            plan = newPlan;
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
                ModbusReadRequestBlueprint req = new ModbusReadRequestBlueprint(slaveId,
                        ChannelInfo.functionCode(b.inputType()), b.start(), b.length(), cfg.maxTries);
                bs.task = registerRegularPoll(req, b.intervalMs(), offset, r -> onRead(bs, r), f -> onFailure(bs, f));
                offset += POLL_OFFSET_MS;
            }
        }
        if (!newPlan.configErrors.isEmpty()) {
            logger.debug("{}: ignoring invalid channels: {}", thing.getUID(), newPlan.configErrors);
        }
        logger.debug("{}: {} blocks: {}", thing.getUID(), blocks.size(), blocks);
        stateDescriptions.removeThing(thing.getUID());
        newPlan.channels.values()
                .forEach(ci -> stateDescriptions.set(ci.uid(), ChannelValues.stateDescription(ci.cfg(), ci.options())));
        // a new or edited item has no value yet, although the channel may be polled for a long time
        newPlan.channels.values().forEach(ci -> repeatState(ci.uid()));
        // channels that are not polled get their first value
        for (ChannelInfo ci : newPlan.channels.values()) {
            if (ci.intervalMs() == 0 && isLinked(ci.uid()) && !lastState.containsKey(ci.uid().getId())) {
                refresh(ci);
            }
        }
        updateProperty(PROPERTY_BLOCKS, blocks.stream().map(Block::toString).collect(Collectors.joining("; ")));
        updateProperty(PROPERTY_REQUESTS_PER_MINUTE,
                String.format(Locale.ROOT, "%.1f", blocks.stream().mapToDouble(b -> 60_000.0 / b.intervalMs()).sum()));
        updateOverallStatus(newPlan);
    }

    /** Whether the plan was not replaced since a callback captured it. */
    private boolean isCurrent(Plan p) {
        return p.equals(plan);
    }

    /** Returns the plan if it still contains the poll of a callback. */
    private @Nullable Plan planOf(BlockState bs) {
        Plan p = plan;
        return p != null && bs.equals(p.blocks.get(bs.block.specs())) ? p : null;
    }

    // ---------------------------------------------------------------- reading

    private void onRead(BlockState bs, AsyncModbusReadResult result) {
        synchronized (planLock) {
            Plan p = planOf(bs);
            if (p != null) {
                onRead(p, bs, result);
            }
        }
    }

    private void onRead(Plan p, BlockState bs, AsyncModbusReadResult result) {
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
            return ChannelValues.decode(ci, blockStart, result);
        } catch (IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException e) {
            logger.debug("{}: cannot decode value: {}", ci.uid(), e.getMessage());
            return UnDefType.UNDEF;
        }
    }

    /** Posts a state unless it equals the last one and was posted a short time ago. */
    private void publish(ChannelUID uid, State state) {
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
    private void stamp(ChannelInfo ci, Event event) {
        Plan p = plan;
        if (p != null) {
            p.timestamps.stream().filter(t -> t.event() == event && t.source().equals(ci.uid().getId()))
                    .forEach(t -> updateState(t.uid(), new DateTimeType()));
        }
    }

    /**
     * An exception response "illegal data address" means that the block covers registers the device does not
     * have, so it is split at once. Other failures split after {@link BlockState#FAILURES_BEFORE_SPLIT} in a row, but
     * only while
     * the device answers: split points are kept, and a device that is switched off would otherwise end up with one
     * request per channel. A block with a single channel cannot be split; its channel becomes UNDEF instead, unless
     * {@link DeviceConfig#errorPolicy} keeps the last value.
     */
    private void onFailure(BlockState bs, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        synchronized (planLock) {
            Plan p = planOf(bs);
            if (p != null) {
                onFailure(p, bs, failure);
            }
        }
    }

    private void onFailure(Plan p, BlockState bs, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        Block b = bs.block;
        readErrors.incrementAndGet();
        Exception cause = failure.getCause();
        boolean errorResponse = answeredWithError(cause);
        boolean illegalAddress = cause instanceof ModbusSlaveErrorResponseException e
                && e.getExceptionCode() == ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS;
        int consecutive = bs.failure(illegalAddress, cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                reads.get());
        if (errorResponse) {
            deviceAnswered();
        } else {
            countFailure(p, bs);
        }
        logger.debug("{}: reading {} failed: {}", thing.getUID(), b, cause.getMessage());
        b.specs().stream().map(s -> p.channels.get(s.id())).filter(Objects::nonNull)
                .forEach(ci -> stamp(ci, Event.READ_ERROR));
        boolean failing = illegalAddress || consecutive >= BlockState.FAILURES_BEFORE_SPLIT;
        // A gateway exception gives no information about the requested range, even if a sibling poll succeeded.
        boolean deviceAnswers = cause instanceof ModbusSlaveErrorResponseException ? errorResponse
                : bs.othersAnswered(reads.get());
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
        if (probing != null) {
            return;
        }
        probing = probe;
        Block b = probe.block;
        logger.debug("{}: {} reads failed in a row, checking the device with {}", thing.getUID(), failuresInRow.get(),
                b);
        submitOneTimePoll(
                new ModbusReadRequestBlueprint(slaveId, ChannelInfo.functionCode(b.inputType()), b.start(), b.length(),
                        config.maxTries),
                r -> finishProbe(probe, current -> onRead(current, probe, r)), f -> finishProbe(probe, current -> {
                    readErrors.incrementAndGet();
                    if (answeredWithError(f.getCause())) {
                        deviceAnswered();
                    } else if (failuresInRow.get() > 0) {
                        unreachable = true;
                    }
                    updateOverallStatus(current);
                }));
    }

    /** A probe from a disposed handler must not clear the new handler's in-flight probe. */
    private void finishProbe(BlockState probe, Consumer<Plan> action) {
        synchronized (planLock) {
            if (probe.equals(probing)) {
                probing = null;
                Plan current = planOf(probe);
                if (current != null) {
                    action.accept(current);
                }
            }
        }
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
                submitOneTimePoll(new ModbusReadRequestBlueprint(slaveId, ChannelInfo.functionCode(b.inputType()),
                        b.start(), b.length(), config.maxTries), r -> onRead(bs, r), f -> onFailure(bs, f));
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

    /** Capture the payload before returning to the script and serialize it with channel read-modify-write cycles. */
    boolean enqueueRawWrite(BiFunction<Integer, Integer, ModbusWriteRequestBlueprint> create) {
        synchronized (planLock) {
            WriteQueue queue = writeQueue;
            if (!canWriteRaw(queue)) {
                return false;
            }
            ModbusWriteRequestBlueprint write = create.apply(slaveId, writeTries());
            return queue.add(() -> submitRawWrite(queue, write));
        }
    }

    private boolean canWriteRaw(WriteQueue queue) {
        ThingStatus status = thing.getStatus();
        // Each initialization owns a new WriteQueue. Ignore requests from a previous initialization.
        return plan != null && queue.equals(writeQueue)
                && (status == ThingStatus.ONLINE || status == ThingStatus.UNKNOWN);
    }

    private @Nullable Future<?> submitRawWrite(WriteQueue queue, ModbusWriteRequestBlueprint write) {
        if (!canWriteRaw(queue)) {
            writeErrors.incrementAndGet();
            return null;
        }
        try {
            return submitOneTimeWrite(write, r -> finishWrite(queue, null, writes::incrementAndGet),
                    f -> finishWrite(queue, null, () -> rawWriteFailed(write, f.getCause())));
        } catch (IllegalStateException e) {
            rawWriteFailed(write, e);
            return null;
        }
    }

    private void rawWriteFailed(ModbusWriteRequestBlueprint write, Exception cause) {
        writeErrors.incrementAndGet();
        logger.debug("{}: raw write at {} failed: {}", thing.getUID(), write.getReference(), cause.getMessage());
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        synchronized (planLock) {
            Plan p = plan;
            ChannelInfo ci = p != null ? p.channels.get(channelUID.getId()) : null;
            if (ci != null) {
                handleCommand(ci, command);
            }
        }
    }

    private void handleCommand(ChannelInfo ci, Command command) {
        ChannelUID channelUID = ci.uid();
        if (command instanceof RefreshType) {
            refresh(ci);
            return;
        }
        // the item may show the command now, so the next poll has to post the value even if it did not change
        lastStateTime.remove(ci.uid().getId());
        if (ci.writeMode() == WriteMode.NEVER) {
            logger.debug("{}: channel is read-only, ignoring {}", channelUID, command);
            return;
        }
        if (!(command instanceof DecimalType || command instanceof QuantityType || command instanceof OnOffType
                || command instanceof UpDownType)) {
            // e.g. STOP of a rollershutter or INCREASE of a dimmer
            logger.debug("{}: unsupported command {}", channelUID, command);
            repeatState(ci.uid());
            return;
        }
        WriteQueue queue = writeQueue;
        boolean onChange = ci.writeMode() == WriteMode.ON_CHANGE;
        try {
            BigDecimal raw = ChannelValues.toRaw(ci, command);
            BitField part = ci.writeBits();
            WriteQueue.Step next;
            Predicate<AsyncModbusReadResult> matches;
            if (part != null) {
                next = fieldWrite(ci, queue, part, raw, command);
                if (!ci.separateCommand()) {
                    // One read for both the comparison and the read-modify-write.
                    queue.add(next);
                    return;
                }
                matches = r -> holdsCommand(ci, r, command);
            } else if ("coil".equals(ci.commandType())) {
                boolean value = raw.signum() != 0;
                ModbusWriteRequestBlueprint write = new ModbusWriteCoilRequestBlueprint(slaveId, ci.commandStart(),
                        value, config.writeMultiple, writeTries());
                next = () -> submitWrite(ci, queue, write);
                matches = ci.separateCommand() ? r -> holdsCommand(ci, r, command)
                        : r -> r.getBits().orElseThrow().getBit(0) == value;
            } else {
                Integer factor = ci.cfg().registerFactor;
                byte[] value = factor != null ? ValueCodec.encodeWithFactor(raw, factor, ci.type().registers)
                        : ValueCodec.encodeRaw(raw, ci.type());
                ModbusWriteRequestBlueprint write = registerWrite(ci, value);
                next = () -> submitWrite(ci, queue, write);
                matches = ci.separateCommand() ? r -> holdsCommand(ci, r, command)
                        : r -> Arrays.equals(ChannelValues.valueBytes(ci, ci.start(), r), value);
            }
            queue.add(
                    onChange ? () -> readThenWrite(ci, queue, readRequest(ci), r -> matches.test(r) ? null : next, next)
                            : next);
        } catch (IllegalArgumentException | ArithmeticException e) {
            logger.warn("{}: cannot write {}: {}", channelUID, command, e.getMessage());
            writeFailed(ci);
        }
    }

    /** Reads the destination registers just before updating the selected bits, even for write-only channels. */
    private WriteQueue.Step fieldWrite(ChannelInfo ci, WriteQueue queue, BitField part, BigDecimal raw,
            Command command) {
        BigInteger content = ci.commandBits() != null || ci.bits() != null ? ValueCodec.encodeBits(raw, part)
                : ValueCodec.rawUnsigned(ValueCodec.encodeRaw(raw, ci.type()));
        ModbusReadRequestBlueprint target = new ModbusReadRequestBlueprint(slaveId,
                ChannelInfo.functionCode(ci.commandType()), ci.commandStart(), ci.type().registers, config.maxTries);
        return () -> readThenWrite(ci, queue, target, r -> {
            byte[] bytes = r.getRegisters().orElseThrow().getBytes();
            if (bytes.length != ci.type().registers * 2) {
                throw new IllegalArgumentException("incomplete command register read");
            }
            byte[] current = ValueCodec.applySwap(bytes, ci.swap());
            byte[] updated = ValueCodec.replaceBits(current, part, content);
            if (ci.writeMode() == WriteMode.ON_CHANGE && !ci.separateCommand()
                    && (ci.commandBits() != null ? holdsCommand(ci, r, command) : Arrays.equals(current, updated))) {
                return null;
            }
            ModbusWriteRequestBlueprint write = registerWrite(ci, updated);
            return () -> submitWrite(ci, queue, write);
        }, null);
    }

    /**
     * Reads the state or the command registers while keeping this write at the front of the queue.
     *
     * @param decide returns the next step, or null if the device already holds the value
     * @param ifUnreadable continue after a failed comparison, but never after a failed read-modify-write read
     */
    private @Nullable Future<?> readThenWrite(ChannelInfo ci, WriteQueue queue, ModbusReadRequestBlueprint request,
            Function<AsyncModbusReadResult, WriteQueue.@Nullable Step> decide, WriteQueue.@Nullable Step ifUnreadable) {
        if (planOf(ci) == null) {
            return null;
        }
        try {
            return submitOneTimePoll(request, r -> completeStep(queue, ci, () -> {
                WriteQueue.Step next;
                try {
                    next = decide.apply(r);
                } catch (IllegalArgumentException | NoSuchElementException | IndexOutOfBoundsException e) {
                    notWritten(ci, e);
                    return null;
                }
                if (next == null) {
                    writesSkipped.incrementAndGet();
                    logger.debug("{}: device already holds the value, write skipped", ci.uid());
                }
                return next;
            }), f -> completeStep(queue, ci, () -> {
                if (ifUnreadable == null) {
                    notWritten(ci, f.getCause());
                }
                return ifUnreadable;
            }));
        } catch (IllegalStateException e) {
            notWritten(ci, e);
            return null;
        }
    }

    private @Nullable Future<?> submitWrite(ChannelInfo ci, WriteQueue queue, ModbusWriteRequestBlueprint write) {
        if (planOf(ci) == null) {
            return null;
        }
        try {
            return submitOneTimeWrite(write, r -> finishWrite(queue, ci, () -> {
                writes.incrementAndGet();
                stamp(ci, Event.WRITE_SUCCESS);
                if (ci.cfg().verify) {
                    scheduleVerify(ci);
                }
            }), f -> finishWrite(queue, ci, () -> notWritten(ci, f.getCause())));
        } catch (IllegalStateException e) {
            // the bridge is gone
            notWritten(ci, e);
            return null;
        }
    }

    /** Re-planning reuses a channel only if its declaration is unchanged within the same initialization. */
    private @Nullable Plan planOf(ChannelInfo ci) {
        Plan current = plan;
        return current != null && ci.equals(current.channels.get(ci.uid().getId())) ? current : null;
    }

    /**
     * The queue belongs to one initialization. A re-plan keeps that queue, but may replace individual channels.
     * Retire a replaced channel's pending step without publishing results or continuing a read-modify-write.
     * Raw writes belong to the queue alone. All queue transitions take the plan lock before the queue lock.
     */
    private void completeStep(WriteQueue queue, @Nullable ChannelInfo ci, Supplier<WriteQueue.@Nullable Step> result) {
        synchronized (planLock) {
            if (plan == null || !queue.equals(writeQueue)) {
                return;
            }
            WriteQueue.Step next = ci == null || planOf(ci) != null ? result.get() : null;
            if (next == null) {
                queue.next();
            } else {
                queue.proceed(next);
            }
        }
    }

    private void finishWrite(WriteQueue queue, @Nullable ChannelInfo ci, Runnable result) {
        completeStep(queue, ci, () -> {
            result.run();
            return null;
        });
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

    private void scheduleVerify(ChannelInfo ci) {
        verifyJobs.removeIf(Future::isDone);
        verifyJobs.add(scheduler.schedule(() -> refresh(ci), VERIFY_DELAY_MS, TimeUnit.MILLISECONDS));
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

    /**
     * Whether the state already shows the command for a separate command address or field, where the raw values
     * of state and command can differ.
     */
    private boolean holdsCommand(ChannelInfo ci, AsyncModbusReadResult result, Command command) {
        State state = decodeOrUndef(ci, ci.start(), result);
        if (command instanceof OnOffType) {
            return state.equals(command);
        }
        BigDecimal current = state instanceof QuantityType<?> quantity ? quantity.toBigDecimal()
                : state instanceof DecimalType decimal ? decimal.toBigDecimal() : null;
        return current != null && current.compareTo(ChannelValues.commandValue(ci, command)) == 0;
    }

    private ModbusReadRequestBlueprint readRequest(ChannelInfo ci) {
        return new ModbusReadRequestBlueprint(slaveId, ChannelInfo.functionCode(ci.inputType()), ci.start(),
                ci.length(), config.maxTries);
    }

    /** Reads one channel immediately and posts the result even if it did not change. */
    private void refresh(ChannelInfo ci) {
        synchronized (planLock) {
            if (ci.writeMode() == WriteMode.ONLY || planOf(ci) == null) {
                return;
            }
            submitOneTimePoll(readRequest(ci), r -> withCurrentChannel(ci, p -> {
                reads.incrementAndGet();
                deviceAnswered();
                lastStateTime.remove(ci.uid().getId());
                State state = decodeOrUndef(ci, ci.start(), r);
                publish(ci.uid(), state);
                checkExpected(ci, state);
                stamp(ci, Event.READ_SUCCESS);
                updateOverallStatus(p);
            }), f -> withCurrentChannel(ci, p -> {
                logger.debug("{}: refresh failed: {}", ci.uid(), f.getCause().getMessage());
                readErrors.incrementAndGet();
                stamp(ci, Event.READ_ERROR);
                // the polls decide this for all other channels
                if (ci.intervalMs() == 0 && errorPolicy == ErrorPolicy.UNDEF) {
                    publish(ci.uid(), UnDefType.UNDEF);
                }
            }));
        }
    }

    private void withCurrentChannel(ChannelInfo ci, Consumer<Plan> action) {
        synchronized (planLock) {
            Plan current = planOf(ci);
            if (current != null) {
                action.accept(current);
            }
        }
    }
}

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
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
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

    /** Unchanged states are posted again after this time so that persistence and rules see the value alive. */
    private static final long FORCE_UPDATE_MS = TimeUnit.MINUTES.toMillis(10);
    /** Consecutive failures after which a block counts as not responding. */
    private static final int FAILURES_BEFORE_SPLIT = 3;
    /** Collects several link changes, e.g. while a file is loaded, into one re-plan. */
    private static final long REPLAN_DELAY_MS = 2000;
    private static final long VERIFY_DELAY_MS = 500;
    /** Spreads the first requests of the blocks a little. */
    private static final long POLL_OFFSET_MS = 50;

    private static final Set<String> ITEM_TYPES = Set.of(CoreItemFactory.NUMBER, CoreItemFactory.SWITCH,
            CoreItemFactory.CONTACT, CoreItemFactory.STRING);

    enum Kind {
        NUMBER,
        SWITCH,
        CONTACT,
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
        ON_CHANGE;

        static WriteMode parse(String text) {
            return RegisterConfig.parseOption(WriteMode.class, "write", text);
        }
    }

    /**
     * Channel configuration after validation and defaulting.
     *
     * @param start protocol address, i.e. the configured address minus {@link DeviceConfig#addressing}
     * @param length number of registers, or bits for coils and discrete inputs
     * @param bits the configured part of the value, or null for the whole value
     */
    record ChannelInfo(ChannelUID uid, Kind kind, RegisterConfig cfg, String inputType, int start, int length,
            DataType type, Swap swap, @Nullable BitField bits, long intervalMs, @Nullable Unit<?> unit,
            WriteMode writeMode) {

        /** The part of the registers that belongs to this channel, or null if it fills them. */
        @Nullable
        BitField writtenBits() {
            BitField configured = bits;
            if (configured == null && (type == DataType.INT8 || type == DataType.UINT8)) {
                return new BitField(0, 8);
            }
            return configured;
        }
    }

    /**
     * @param words register values that will be on the device after the write, null for coils
     * @param coil coil value after the write, null for registers
     */
    record WriteRequest(ModbusWriteRequestBlueprint request, int start, int @Nullable [] words,
            @Nullable Boolean coil) {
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

        BlockState(Block block) {
            this.block = block;
        }

        synchronized void success() {
            consecutiveFailures = 0;
            rejected = false;
            ok++;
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
     * A complete set of resolved channels and active polls. It is replaced as a whole on every re-plan, so a
     * callback can tell from the plan it captured whether its result is still wanted.
     */
    private static final class Plan {
        private final Map<String, ChannelInfo> channels;
        private final Map<Block, BlockState> blocks = new ConcurrentHashMap<>();
        private final List<String> configErrors;

        Plan(Map<String, ChannelInfo> channels, List<String> configErrors) {
            this.channels = channels;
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
    private @Nullable ScheduledFuture<?> replanJob;
    private @Nullable ScheduledFuture<?> statisticsJob;
    private final Set<ScheduledFuture<?>> verifyJobs = ConcurrentHashMap.newKeySet();
    private volatile WriteQueue writeQueue = new WriteQueue(this::onWriteRejected);

    /** Why channels without channel type cannot be used, by channel id. */
    private final Map<String, String> declarationErrors = new ConcurrentHashMap<>();
    private final Set<String> splitPoints = ConcurrentHashMap.newKeySet();
    private final Map<String, State> lastState = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStateTime = new ConcurrentHashMap<>();
    /** Last known content of holding registers and coils by address, used by {@code write: on-change}. */
    private final Map<Integer, Integer> holdingWords = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> coilBits = new ConcurrentHashMap<>();

    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong readErrors = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();
    private final AtomicLong writesSkipped = new AtomicLong();
    private final AtomicLong writeErrors = new AtomicLong();

    public GenericDeviceHandler(Thing thing) {
        super(thing);
    }

    @Override
    public void modbusInitialize() {
        DeviceConfig cfg = getConfigAs(DeviceConfig.class);
        config = cfg;
        Integer slave = cfg.slave;
        try {
            slaveId = slave != null ? slave : getSlaveId();
        } catch (IllegalStateException e) {
            updateStatus(ThingStatusDetail.BRIDGE_OFFLINE, e.getMessage());
            return;
        }
        try {
            blockMode = RegisterConfig.parseOption(BlockPlanner.Mode.class, "blocks", cfg.blocks);
            Swap.parse(cfg.swap);
        } catch (IllegalArgumentException e) {
            updateStatus(ThingStatusDetail.CONFIGURATION_ERROR, e.getMessage());
            return;
        }
        splitPoints.clear();
        String stored = thing.getProperties().get(PROPERTY_SPLIT_POINTS);
        if (stored != null) {
            Arrays.stream(stored.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(splitPoints::add);
        }
        applyItemTypes();
        writeQueue = new WriteQueue(this::onWriteRejected);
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
        for (String text : List.of("nanValue", "block")) {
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
        lastState.clear();
        lastStateTime.clear();
        holdingWords.clear();
        coilBits.clear();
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
     * Replaces the polls: resolves all channels, plans the blocks for the linked ones and registers one poll per
     * block. Invalid channels are skipped and reported in the Thing status.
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
            if (old != null) {
                for (BlockState bs : old.blocks.values()) {
                    PollTask task = bs.task;
                    if (task != null) {
                        unregisterRegularPoll(task);
                    }
                }
            }
            Map<String, ChannelInfo> channels = new HashMap<>();
            List<String> errors = new ArrayList<>();
            List<Spec> specs = new ArrayList<>();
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
                    ChannelInfo ci = resolve(ch, cfg);
                    channels.put(id, ci);
                    if (isLinked(ch.getUID())) {
                        specs.add(
                                new Spec(id, ci.inputType(), ci.start(), ci.length(), ci.intervalMs(), ci.cfg().block));
                    }
                } catch (IllegalArgumentException e) {
                    errors.add(id + ": " + e.getMessage());
                }
            }
            blocks = BlockPlanner.plan(specs, blockMode, cfg.maxBlockRegisters, cfg.maxGap,
                    cfg.adaptive ? Set.copyOf(splitPoints) : Set.of());
            newPlan = new Plan(Map.copyOf(channels), List.copyOf(errors));
            // publish the plan before registering, so that the first results find it
            plan = newPlan;
            long offset = 0;
            for (Block b : blocks) {
                BlockState bs = new BlockState(b);
                newPlan.blocks.put(b, bs);
                Plan p = newPlan;
                ModbusReadRequestBlueprint req = new ModbusReadRequestBlueprint(slaveId, functionCode(b.inputType()),
                        b.start(), b.length(), cfg.maxTries);
                bs.task = registerRegularPoll(req, b.intervalMs(), offset, r -> onRead(p, b, r),
                        f -> onFailure(p, b, f));
                offset += POLL_OFFSET_MS;
            }
        }
        if (!newPlan.configErrors.isEmpty()) {
            logger.debug("{}: ignoring invalid channels: {}", thing.getUID(), newPlan.configErrors);
        }
        logger.debug("{}: {} blocks: {}", thing.getUID(), blocks.size(), blocks);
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
        Integer interval = rc.scanInterval;
        int seconds = interval != null ? interval : cfg.scanInterval;
        Unit<?> unit = null;
        String unitText = rc.unitOfMeasurement;
        if (unitText != null && !unitText.isBlank()) {
            unit = UnitUtils.parseUnit(unitText.trim());
            if (unit == null) {
                throw new IllegalArgumentException("unknown unit " + unitText);
            }
        }
        return new ChannelInfo(ch.getUID(), kind, rc, inputType, start, length, type,
                Swap.parse(swap != null && !swap.isBlank() ? swap : cfg.swap),
                BlockPlanner.isBitType(inputType) ? null : bitField(rc, type),
                TimeUnit.SECONDS.toMillis(Math.max(1, seconds)), unit, WriteMode.parse(rc.write));
    }

    private static @Nullable BitField bitField(RegisterConfig rc, DataType type) {
        Integer bit = rc.bit;
        if (bit == null) {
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

    // ---------------------------------------------------------------- reading

    private void onRead(Plan p, Block b, AsyncModbusReadResult result) {
        if (!isCurrent(p)) {
            return;
        }
        reads.incrementAndGet();
        BlockState bs = p.blocks.get(b);
        if (bs != null) {
            bs.success();
        }
        remember(b.inputType(), b.start(), b.length(), result);
        for (Spec s : b.specs()) {
            ChannelInfo ci = p.channels.get(s.id());
            if (ci != null) {
                publish(ci.uid(), decodeOrUndef(ci, b.start(), result));
            }
        }
        updateOverallStatus(p);
    }

    /** Keeps the register and coil contents for {@code write: on-change}. */
    private void remember(String inputType, int start, int length, AsyncModbusReadResult result) {
        if ("holding".equals(inputType)) {
            result.getRegisters().ifPresent(regs -> {
                for (int i = 0; i < regs.size(); i++) {
                    holdingWords.put(start + i, regs.getRegister(i));
                }
            });
        } else if ("coil".equals(inputType)) {
            result.getBits().ifPresent(bits -> {
                for (int i = 0; i < Math.min(length, bits.size()); i++) {
                    coilBits.put(start + i, bits.getBit(i));
                }
            });
        }
    }

    private void forget(String inputType, int start, int length) {
        for (int address = start; address < start + length; address++) {
            if ("holding".equals(inputType)) {
                holdingWords.remove(address);
            } else if ("coil".equals(inputType)) {
                coilBits.remove(address);
            }
        }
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
        int off = ci.start() - blockStart;
        BitArray coils = result.getBits().orElse(null);
        if (coils != null) {
            return boolState(ci.kind(), coils.getBit(off));
        }
        ModbusRegisterArray regs = result.getRegisters()
                .orElseThrow(() -> new IllegalArgumentException("result without registers"));
        byte[] raw = Arrays.copyOfRange(regs.getBytes(), off * 2, (off + ci.length()) * 2);
        byte[] b = ValueCodec.applySwap(raw, ci.swap());
        RegisterConfig rc = ci.cfg();
        String nan = rc.nanValue;
        if (nan != null && !nan.isBlank() && ValueCodec.rawUnsigned(b).equals(ValueCodec.parseNan(nan, b.length))) {
            return UnDefType.UNDEF;
        }
        if (ci.type() == DataType.STRING) {
            return new StringType(ValueCodec.decodeString(b));
        }
        BitField bits = ci.bits();
        BigDecimal rawValue = bits != null ? new BigDecimal(ValueCodec.decodeBits(b, bits))
                : ValueCodec.decodeRaw(b, ci.type());
        if (ci.kind() == Kind.SWITCH || ci.kind() == Kind.CONTACT) {
            return boolState(ci.kind(), rawValue.signum() != 0);
        }
        BigDecimal value = ValueCodec.scale(rawValue, rc.scale, rc.offset, rc.precision);
        if (ci.kind() == Kind.STRING) {
            return new StringType(value.toPlainString());
        }
        Unit<?> unit = ci.unit();
        return unit != null ? new QuantityType<>(value, unit) : new DecimalType(value);
    }

    private static State boolState(Kind kind, boolean value) {
        return switch (kind) {
            case CONTACT -> value ? OpenClosedType.OPEN : OpenClosedType.CLOSED;
            case NUMBER -> new DecimalType(value ? 1 : 0);
            case STRING -> new StringType(Boolean.toString(value));
            case SWITCH -> OnOffType.from(value);
        };
    }

    /** Posts a state unless it equals the last one and was posted less than {@link #FORCE_UPDATE_MS} ago. */
    private void publish(ChannelUID uid, State state) {
        String id = uid.getId();
        long now = System.currentTimeMillis();
        Long time = lastStateTime.get(id);
        if (state.equals(lastState.get(id)) && time != null && now - time < FORCE_UPDATE_MS) {
            return;
        }
        lastState.put(id, state);
        lastStateTime.put(id, now);
        updateState(uid, state);
    }

    /**
     * An exception response "illegal data address" means that the block covers registers the device does not
     * have, so it is split at once. Other failures split after {@link #FAILURES_BEFORE_SPLIT} in a row, but only while
     * the device answers: split points are kept, and a device that is switched off would otherwise end up with one
     * request per channel. A block with a single channel cannot be split; its channel becomes UNDEF instead.
     */
    private void onFailure(Plan p, Block b, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        if (!isCurrent(p)) {
            return;
        }
        readErrors.incrementAndGet();
        Exception cause = failure.getCause();
        boolean errorResponse = cause instanceof ModbusSlaveErrorResponseException;
        boolean illegalAddress = cause instanceof ModbusSlaveErrorResponseException e
                && e.getExceptionCode() == ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS;
        BlockState bs = p.blocks.get(b);
        int consecutive = bs != null
                ? bs.failure(illegalAddress, cause.getClass().getSimpleName() + ": " + cause.getMessage(), reads.get())
                : 0;
        logger.debug("{}: reading {} failed: {}", thing.getUID(), b, cause.getMessage());
        // the device may have been restarted, so on-change must not trust the old content
        forget(b.inputType(), b.start(), b.length());
        boolean failing = illegalAddress || consecutive >= FAILURES_BEFORE_SPLIT;
        boolean deviceAnswers = errorResponse || (bs != null && bs.othersAnswered(reads.get()));
        if (failing && deviceAnswers && config.adaptive) {
            String key = BlockPlanner.splitPointFor(b);
            if (key != null && splitPoints.add(key)) {
                logger.debug("{}: splitting {} at {}", thing.getUID(), b.name(), key);
                updateProperty(PROPERTY_SPLIT_POINTS, String.join(",", new LinkedHashSet<>(splitPoints)));
                scheduleReplan(0);
                return;
            }
        }
        if (failing) {
            for (Spec s : b.specs()) {
                ChannelInfo ci = p.channels.get(s.id());
                if (ci != null) {
                    publish(ci.uid(), UnDefType.UNDEF);
                }
            }
        }
        updateOverallStatus(p);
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
                : "@text/status.invalid-channels [\"" + String.join("; ", p.configErrors).replace('"', '\'') + "\"]";
        long failing = p.blocks.values().stream().filter(BlockState::isFailing).count();
        ThingStatusInfo current = thing.getStatusInfo();
        ThingStatus status = ThingStatus.ONLINE;
        ThingStatusDetail detail = ThingStatusDetail.NONE;
        String description;
        if (p.blocks.isEmpty() && configText != null) {
            status = ThingStatus.OFFLINE;
            detail = ThingStatusDetail.CONFIGURATION_ERROR;
            description = configText;
        } else if (p.blocks.isEmpty()) {
            description = "@text/status.no-linked-channels";
        } else if (failing == 0) {
            if (p.blocks.values().stream().noneMatch(BlockState::hasAnswered)) {
                if (current.getStatus() == ThingStatus.OFFLINE) {
                    return;
                }
                status = current.getStatus();
            }
            description = configText;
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
        if (ci.writeMode() == WriteMode.NEVER) {
            logger.debug("{}: channel is read-only, ignoring {}", channelUID, command);
            return;
        }
        WriteQueue queue = writeQueue;
        try {
            BitField bits = "holding".equals(ci.inputType()) ? ci.writtenBits() : null;
            if (bits != null) {
                BigInteger content = encodeBits(ci, command);
                queue.add(() -> readForUpdate(p, ci, bits, content, queue));
            } else {
                WriteRequest wr = buildWrite(ci, command);
                queue.add(() -> submitWrite(p, ci, wr, queue));
            }
        } catch (IllegalArgumentException | ArithmeticException e) {
            writeErrors.incrementAndGet();
            logger.warn("{}: cannot write {}: {}", channelUID, command, e.getMessage());
        }
    }

    /** Reads the registers of a channel and writes them back with only the bits of the channel changed. */
    private Future<?> readForUpdate(Plan p, ChannelInfo ci, BitField bits, BigInteger content, WriteQueue queue) {
        return submitOneTimePoll(readRequest(ci), r -> {
            remember(ci.inputType(), ci.start(), ci.length(), r);
            ModbusRegisterArray current = r.getRegisters().orElseThrow();
            byte[] updated = ValueCodec.replaceBits(ValueCodec.applySwap(current.getBytes(), ci.swap()), bits, content);
            WriteRequest wr = registerWrite(ci, updated);
            queue.proceed(() -> submitWrite(p, ci, wr, queue));
        }, f -> {
            writeErrors.incrementAndGet();
            logger.debug("{}: not written, reading the other bits failed: {}", ci.uid(), f.getCause().getMessage());
            queue.next();
        });
    }

    private @Nullable Future<?> submitWrite(Plan p, ChannelInfo ci, WriteRequest wr, WriteQueue queue) {
        if (ci.writeMode() == WriteMode.ON_CHANGE && deviceHolds(wr)) {
            writesSkipped.incrementAndGet();
            logger.debug("{}: device already holds the value, write skipped", ci.uid());
            return null;
        }
        return submitOneTimeWrite(wr.request(), r -> {
            onWritten(p, ci, wr);
            queue.next();
        }, f -> {
            writeErrors.incrementAndGet();
            forget(ci.inputType(), ci.start(), ci.length());
            logger.debug("{}: writing failed: {}", ci.uid(), f.getCause().getMessage());
            queue.next();
        });
    }

    private void onWriteRejected(IllegalStateException e) {
        writeErrors.incrementAndGet();
        logger.debug("{}: not written: {}", thing.getUID(), e.getMessage());
    }

    private boolean deviceHolds(WriteRequest wr) {
        Boolean coil = wr.coil();
        if (coil != null) {
            return coil.equals(coilBits.get(wr.start()));
        }
        int[] words = Objects.requireNonNull(wr.words());
        for (int i = 0; i < words.length; i++) {
            Integer known = holdingWords.get(wr.start() + i);
            if (known == null || known != words[i]) {
                return false;
            }
        }
        return true;
    }

    private void onWritten(Plan p, ChannelInfo ci, WriteRequest wr) {
        writes.incrementAndGet();
        Boolean coil = wr.coil();
        int[] words = wr.words();
        if (coil != null) {
            coilBits.put(wr.start(), coil);
        } else if (words != null) {
            for (int i = 0; i < words.length; i++) {
                holdingWords.put(wr.start() + i, words[i]);
            }
        }
        if (ci.cfg().verify) {
            synchronized (planLock) {
                if (isCurrent(p)) {
                    verifyJobs.removeIf(Future::isDone);
                    verifyJobs.add(scheduler.schedule(() -> refresh(p, ci), VERIFY_DELAY_MS, TimeUnit.MILLISECONDS));
                }
            }
        }
    }

    /**
     * Converts a command into a Modbus write that replaces the whole value: unit conversion, inverse scaling, encoding
     * and swap.
     *
     * @throws IllegalArgumentException if the channel or the value cannot be written
     */
    private WriteRequest buildWrite(ChannelInfo ci, Command command) {
        if ("coil".equals(ci.inputType())) {
            boolean value = toBool(command);
            return new WriteRequest(
                    new ModbusWriteCoilRequestBlueprint(slaveId, ci.start(), value, false, config.maxTries), ci.start(),
                    null, value);
        }
        if (!"holding".equals(ci.inputType())) {
            throw new IllegalArgumentException("only holding registers and coils are writable");
        }
        return registerWrite(ci, ValueCodec.encodeRaw(toRaw(ci, command), ci.type()));
    }

    /** Uses function 6 for one register and 16 for several. */
    private WriteRequest registerWrite(ChannelInfo ci, byte[] value) {
        int[] words = ValueCodec.toRegisters(ValueCodec.applySwap(value, ci.swap()));
        return new WriteRequest(new ModbusWriteRegisterRequestBlueprint(slaveId, ci.start(),
                new ModbusRegisterArray(words), words.length > 1, config.maxTries), ci.start(), words, null);
    }

    private static BigInteger encodeBits(ChannelInfo ci, Command command) {
        BigDecimal raw = toRaw(ci, command);
        BitField bits = ci.bits();
        return bits != null ? ValueCodec.encodeBits(raw, bits)
                : ValueCodec.rawUnsigned(ValueCodec.encodeRaw(raw, ci.type()));
    }

    private static BigDecimal toRaw(ChannelInfo ci, Command command) {
        if (command instanceof OnOffType onOff) {
            return onOff == OnOffType.ON ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        BigDecimal value;
        Unit<?> unit = ci.unit();
        if (command instanceof QuantityType<?> quantity) {
            value = (unit != null ? toUnit(quantity, unit) : quantity).toBigDecimal();
        } else if (command instanceof DecimalType decimal) {
            value = decimal.toBigDecimal();
        } else {
            throw new IllegalArgumentException("unsupported command type " + command.getClass().getSimpleName());
        }
        return ValueCodec.unscale(value, ci.cfg().scale, ci.cfg().offset);
    }

    private static boolean toBool(Command command) {
        if (command instanceof OnOffType onOff) {
            return onOff == OnOffType.ON;
        }
        if (command instanceof DecimalType decimal) {
            return decimal.toBigDecimal().signum() != 0;
        }
        throw new IllegalArgumentException("unsupported command type " + command.getClass().getSimpleName());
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
        submitOneTimePoll(readRequest(ci), r -> {
            if (!isCurrent(p)) {
                return;
            }
            remember(ci.inputType(), ci.start(), ci.length(), r);
            lastStateTime.remove(ci.uid().getId());
            publish(ci.uid(), decodeOrUndef(ci, ci.start(), r));
        }, f -> logger.debug("{}: refresh failed: {}", ci.uid(), f.getCause().getMessage()));
    }
}

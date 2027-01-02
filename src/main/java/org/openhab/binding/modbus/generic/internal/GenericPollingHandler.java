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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Block;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Spec;
import org.openhab.binding.modbus.generic.internal.ChannelInfo.WriteMode;
import org.openhab.core.io.transport.modbus.AsyncModbusFailure;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.ModbusFailureCallback;
import org.openhab.core.io.transport.modbus.ModbusReadCallback;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.exception.ModbusSlaveErrorResponseException;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;

/**
 * Reading part of {@link GenericDeviceHandler}: plans the read requests from the linked channels with
 * {@link BlockPlanner}, registers one poll per block, decodes the results and derives the Thing status.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
abstract class GenericPollingHandler extends GenericHandlerBase {

    // Access only under planLock. A queued command owns its slot before it receives a write response.
    static final class PendingWrite {
        final long queuedAt = System.nanoTime();
        final @Nullable State previous;
        final Predicate<AsyncModbusReadResult> matches;
        @Nullable
        ScheduledFuture<?> expiry;

        PendingWrite(@Nullable State previous, Predicate<AsyncModbusReadResult> matches) {
            this.previous = previous;
            this.matches = matches;
        }
    }

    final Map<String, PendingWrite> pendingWrites = new HashMap<>();

    void cancelSettlement(String id) {
        PendingWrite previous = pendingWrites.remove(id);
        if (previous != null) {
            cancel(previous.expiry);
        }
    }

    @Nullable
    PendingWrite beginSettlement(ChannelInfo ci, Predicate<AsyncModbusReadResult> matches) {
        if (ci.cfg().writeSettleTime.signum() == 0 || ci.writeMode() == WriteMode.ONLY) {
            return null;
        }
        String id = ci.uid().getId();
        PendingWrite pending = new PendingWrite(lastState.get(id), matches);
        pendingWrites.put(id, pending);
        return pending;
    }

    void settle(ChannelInfo ci, @Nullable PendingWrite pending) {
        String id = ci.uid().getId();
        if (pending == null || !pending.equals(pendingWrites.get(id))) {
            return;
        }
        pending.expiry = scheduler.schedule(() -> {
            synchronized (planLock) {
                if (pendingWrites.remove(id, pending)) {
                    refresh(ci);
                }
            }
        }, ChannelInfo.millis(ci.cfg().writeSettleTime), TimeUnit.MILLISECONDS);
    }

    /** Suppress only repeats of the decoded state seen before the command. */
    void acceptRead(ChannelInfo ci, int start, AsyncModbusReadResult result) {
        State state = decodeOrUndef(ci, start, result);
        String id = ci.uid().getId();
        PendingWrite pending = pendingWrites.get(id);
        if (pending != null) {
            // A poll can overtake a queued write. Bound this guard separately from the response timer.
            boolean waiting = pending.expiry != null || System.nanoTime() - pending.queuedAt < TimeUnit.MILLISECONDS
                    .toNanos(ChannelInfo.millis(ci.cfg().writeSettleTime));
            if (waiting && state != UnDefType.UNDEF && state.equals(pending.previous)
                    && !pending.matches.test(result)) {
                return;
            }
            cancelSettlement(id);
            lastStateTime.remove(id);
        }
        publish(ci, state);
        checkExpected(ci, state);
    }

    GenericPollingHandler(Thing thing, GenericStateDescriptionProvider stateDescriptions) {
        super(thing, stateDescriptions);
    }

    void scheduleReplan(long delayMs) {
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
    void replan() {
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
                            ci.runs().isEmpty() ? ci.cfg().block : "none"))
                    .toList();
            blocks = BlockPlanner.plan(specs, blockMode, cfg.maxBlockRegisters, cfg.maxGap,
                    cfg.adaptive ? Set.copyOf(splitPoints) : Set.of());
            newPlan = new Plan(Map.copyOf(channels), List.copyOf(timestamps), !wanted.isEmpty(), List.copyOf(errors));
            if (old != null) {
                old.channels.forEach((id, previous) -> {
                    if (!previous.equals(channels.get(id))) {
                        cancelSettlement(id);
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
                stopPoll(bs);
            }
            // the first polls are spread out a little instead of starting all at once
            long offset = POLL_OFFSET_MS;
            for (BlockState bs : added) {
                Block b = bs.block;
                ModbusReadRequestBlueprint req = new ModbusReadRequestBlueprint(slaveId,
                        ChannelInfo.functionCode(b.inputType()), b.start(), b.length(), cfg.maxTries);
                bs.poll = startPoll(req, b.intervalMs(), offset, r -> onRead(bs, r), f -> onFailure(bs, f));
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
        updateProperty(PROPERTY_BLOCKS, blocks.stream().map(b -> {
            ChannelInfo ci = newPlan.channels.get(b.specs().getFirst().id());
            return b + (ci == null ? ""
                    : ci.runs().stream().skip(1).map(run -> " then " + run.start() + "+" + run.length())
                            .collect(Collectors.joining()));
        }).collect(Collectors.joining("; ")));
        updateProperty(PROPERTY_REQUESTS_PER_MINUTE,
                String.format(Locale.ROOT, "%.1f", blocks.stream().mapToDouble(b -> {
                    ChannelInfo ci = newPlan.channels.get(b.specs().getFirst().id());
                    return 60_000.0 * (ci == null ? 1 : Math.max(1, ci.runs().size())) / b.intervalMs();
                }).sum()));
        updateOverallStatus(newPlan);
    }

    /**
     * Polls a block at a fixed rate. Core schedules {@code registerRegularPoll} with a fixed delay, so the time of each
     * transaction, retries included, would delay all following polls and the interval would drift. A cycle is skipped
     * while the previous read of the block is still running, so that requests cannot pile up.
     */
    ScheduledFuture<?> startPoll(ModbusReadRequestBlueprint request, long periodMs, long delayMs,
            ModbusReadCallback onRead, ModbusFailureCallback<ModbusReadRequestBlueprint> onFailure) {
        AtomicReference<@Nullable Future<?>> running = new AtomicReference<>();
        return scheduler.scheduleAtFixedRate(() -> {
            Future<?> previous = running.get();
            if (previous != null && !previous.isDone()) {
                logger.debug("{}: skipping a poll of {}+{}, the previous one is still running", thing.getUID(),
                        request.getReference(), request.getDataLength());
                return;
            }
            try {
                running.set(submitOneTimePoll(request, onRead, onFailure));
            } catch (RuntimeException e) {
                // an exception would end the schedule; the bridge can go away before the poll is stopped
                logger.debug("{}: poll of {}+{} not sent: {}", thing.getUID(), request.getReference(),
                        request.getDataLength(), e.getMessage());
            }
        }, delayMs, periodMs, TimeUnit.MILLISECONDS);
    }

    void stopPoll(ScheduledFuture<?> poll) {
        poll.cancel(false);
    }

    void stopPoll(BlockState bs) {
        ScheduledFuture<?> poll = bs.poll;
        if (poll != null) {
            stopPoll(poll);
            bs.poll = null;
        }
    }

    /** Whether the plan was not replaced since a callback captured it. */
    boolean isCurrent(Plan p) {
        return p.equals(plan);
    }

    /** Returns the plan if it still contains the poll of a callback. */
    @Nullable
    Plan planOf(BlockState bs) {
        Plan p = plan;
        return p != null && bs.equals(p.blocks.get(bs.block.specs())) ? p : null;
    }

    // ---------------------------------------------------------------- reading

    void onRead(BlockState bs, AsyncModbusReadResult result) {
        synchronized (planLock) {
            Plan p = planOf(bs);
            if (p != null) {
                ChannelInfo ci = p.channels.get(bs.block.specs().getFirst().id());
                if (ci != null && ci.runs().size() > 1) {
                    collect(p, ci, result, r -> onRead(p, bs, r), f -> onFailure(p, bs, f));
                } else {
                    onRead(p, bs, result);
                }
            }
        }
    }

    /** Only the first run is scheduled. Each callback requests the next run of this same sample. */
    private void collect(Plan p, ChannelInfo ci, AsyncModbusReadResult first, ModbusReadCallback success,
            ModbusFailureCallback<ModbusReadRequestBlueprint> failure) {
        byte[] record = new byte[2 * ci.runs().stream().mapToInt(ChannelInfo.Run::length).sum()];
        p.pending.put(ci.uid(), record);
        append(p, ci, first, record, 0, 0, success, failure);
    }

    private void append(Plan p, ChannelInfo ci, AsyncModbusReadResult part, byte[] record, int pos, int index,
            ModbusReadCallback success, ModbusFailureCallback<ModbusReadRequestBlueprint> failure) {
        var regs = part.getRegisters().orElse(null);
        var run = ci.runs().get(index);
        if (regs == null || regs.size() != run.length() || part.getRequest().getReference() != run.start()) {
            p.pending.remove(ci.uid());
            failure.handle(new AsyncModbusFailure<>(part.getRequest(),
                    new IllegalArgumentException("incomplete register run at " + run.start())));
            return;
        }
        int size = 2 * run.length();
        System.arraycopy(regs.getBytes(), 0, record, pos, size);
        if (index + 1 == ci.runs().size()) {
            p.pending.remove(ci.uid());
            success.handle(new AsyncModbusReadResult(part.getRequest(), new ModbusRegisterArray(record)));
            return;
        }
        reads.incrementAndGet();
        var next = ci.runs().get(index + 1);
        var request = new ModbusReadRequestBlueprint(slaveId, ChannelInfo.functionCode(ci.inputType()), next.start(),
                next.length(), config.maxTries);
        submitOneTimePoll(request, result -> {
            synchronized (planLock) {
                // Each sample has its own byte array. Equal readings must still identify different samples.
                if (isCurrent(p) && Objects.equals(p.pending.get(ci.uid()), record)) {
                    append(p, ci, result, record, pos + size, index + 1, success, failure);
                }
            }
        }, error -> {
            synchronized (planLock) {
                if (isCurrent(p) && p.pending.remove(ci.uid(), record)) {
                    failure.handle(error);
                }
            }
        });
    }

    void onRead(Plan p, BlockState bs, AsyncModbusReadResult result) {
        Block b = bs.block;
        reads.incrementAndGet();
        deviceAnswered();
        bs.success();
        for (Spec s : b.specs()) {
            ChannelInfo ci = p.channels.get(s.id());
            if (ci != null) {
                acceptRead(ci, b.start(), result);
                stamp(ci, Event.READ_SUCCESS);
            }
        }
        updateOverallStatus(p);
    }

    /**
     * An exception response "illegal data address" means that the block covers registers the device does not
     * have, so it is split at once. Other failures split after {@link BlockState#FAILURES_BEFORE_SPLIT} in a row, but
     * only while
     * the device answers: split points are kept, and a device that is switched off would otherwise end up with one
     * request per channel. A block with a single channel cannot be split; its channel becomes UNDEF instead, unless
     * {@link ChannelInfo#errorPolicy()} keeps the last value.
     */
    void onFailure(BlockState bs, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        synchronized (planLock) {
            Plan p = planOf(bs);
            if (p != null) {
                onFailure(p, bs, failure);
            }
        }
    }

    void onFailure(Plan p, BlockState bs, AsyncModbusFailure<ModbusReadRequestBlueprint> failure) {
        Block b = bs.block;
        readErrors.incrementAndGet();
        ChannelInfo first = p.channels.get(b.specs().getFirst().id());
        boolean sparse = first != null && first.runs().size() > 1;
        if (first != null && sparse) {
            p.pending.remove(first.uid());
        }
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
        if (sparse || failing) {
            clearFailedChannels(p, b);
        }
        updateOverallStatus(p);
    }

    private void clearFailedChannels(Plan p, Block block) {
        for (Spec s : block.specs()) {
            ChannelInfo ci = p.channels.get(s.id());
            if (ci != null && ci.errorPolicy() == ErrorPolicy.UNDEF) {
                publish(ci, UnDefType.UNDEF);
            }
        }
    }

    /** A gateway answers with these codes in place of a device that it cannot reach. */
    static boolean isGatewayError(ModbusSlaveErrorResponseException e) {
        return e.getExceptionCode() == ModbusSlaveErrorResponseException.GATEWAY_PATH_UNVAVAILABLE
                || e.getExceptionCode() == ModbusSlaveErrorResponseException.GATEWAY_TARGET_DEVICE_FAILED_TO_RESPOND;
    }

    /** Whether the device itself answered, with an exception code, and not a gateway in its place. */
    static boolean answeredWithError(Exception cause) {
        return cause instanceof ModbusSlaveErrorResponseException e && !isGatewayError(e);
    }

    void deviceAnswered() {
        failuresInRow.set(0);
        unreachable = false;
    }

    /**
     * Counts a read without answer. Blocks that never answered do not count once another block has answered, because
     * some devices stay silent for registers that they do not have. After {@value #FAILURES_BEFORE_PROBE} failures in a
     * row, the smallest block that answered before is read: if it fails too, the device is unreachable, otherwise only
     * some blocks fail. If no block has answered yet, the device is unreachable at once.
     */
    void countFailure(Plan p, BlockState bs) {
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
                r -> finishProbe(probe, current -> onRead(probe, r)), f -> finishProbe(probe, current -> {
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
    void finishProbe(BlockState probe, Consumer<Plan> action) {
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
    void updateOverallStatus(Plan p) {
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
     * The device stopped answering: all polled channels with {@code errorPolicy: undef} become UNDEF, also those of
     * blocks that are read rarely and have not failed yet.
     */
    void deviceLost(Plan p) {
        p.pending.clear();
        for (BlockState bs : p.blocks.values()) {
            bs.markStale();
            clearFailedChannels(p, bs.block);
        }
    }

    /** The device answers again: reads the blocks at once that were not read since, instead of at their interval. */
    void deviceBack(Plan p) {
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
    void checkExpected(ChannelInfo ci, State state) {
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

    static boolean matches(String expect, State state) {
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
    static String plain(State state) {
        if (state instanceof QuantityType<?> quantity) {
            return quantity.toBigDecimal().toPlainString();
        }
        if (state instanceof DecimalType decimal) {
            return decimal.toBigDecimal().toPlainString();
        }
        return state.toString();
    }

    @Nullable
    String withUnexpected(@Nullable String configText) {
        if (unexpected.isEmpty()) {
            return configText;
        }
        // invalid channels matter more, and one status text can refer to only one translation
        return configText != null ? configText
                : text("status.unexpected-values",
                        unexpected.values().stream().sorted().collect(Collectors.joining("; ")));
    }

    /** Reads one channel immediately and posts the result even if it did not change. */
    void refresh(ChannelInfo ci) {
        synchronized (planLock) {
            if (ci.writeMode() == WriteMode.ONLY || planOf(ci) == null) {
                return;
            }
            ModbusReadCallback success = r -> withCurrentChannel(ci, p -> {
                reads.incrementAndGet();
                deviceAnswered();
                lastStateTime.remove(ci.uid().getId());
                acceptRead(ci, ci.start(), r);
                stamp(ci, Event.READ_SUCCESS);
                updateOverallStatus(p);
            });
            ModbusFailureCallback<ModbusReadRequestBlueprint> failure = f -> withCurrentChannel(ci, p -> {
                p.pending.remove(ci.uid());
                logger.debug("{}: refresh failed: {}", ci.uid(), f.getCause().getMessage());
                readErrors.incrementAndGet();
                stamp(ci, Event.READ_ERROR);
                // the polls decide this for all other channels
                if ((ci.intervalMs() == 0 || ci.runs().size() > 1) && ci.errorPolicy() == ErrorPolicy.UNDEF) {
                    publish(ci, UnDefType.UNDEF);
                }
            });
            if (ci.runs().size() > 1) {
                submitOneTimePoll(readRequest(ci),
                        r -> withCurrentChannel(ci, p -> collect(p, ci, r, success, failure)), failure);
            } else {
                submitOneTimePoll(readRequest(ci), success, failure);
            }
        }
    }

    void withCurrentChannel(ChannelInfo ci, Consumer<Plan> action) {
        synchronized (planLock) {
            Plan current = planOf(ci);
            if (current != null) {
                action.accept(current);
            }
        }
    }
}

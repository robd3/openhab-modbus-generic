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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.ChannelInfo.WriteMode;
import org.openhab.binding.modbus.generic.internal.ValueCodec.BitField;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.AsyncModbusWriteResult;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.ModbusWriteCoilRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRegisterRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRequestBlueprint;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;

/**
 * Writing part of {@link GenericDeviceHandler}: turns commands into write requests, including read-modify-write of
 * register parts, and sends them one after the other through the {@link WriteQueue}.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
abstract class GenericWritingHandler extends GenericPollingHandler {

    GenericWritingHandler(Thing thing, GenericStateDescriptionProvider stateDescriptions) {
        super(thing, stateDescriptions);
    }

    /** Capture the payload before returning to the script and serialize it with channel read-modify-write cycles. */
    CompletableFuture<AsyncModbusWriteResult> enqueueRawWrite(
            BiFunction<Integer, Integer, ModbusWriteRequestBlueprint> create) {
        synchronized (planLock) {
            WriteQueue queue = writeQueue;
            if (!canWriteRaw(queue)) {
                return GenericActions.unavailable();
            }
            ModbusWriteRequestBlueprint write = create.apply(slaveId, writeTries());
            CompletableFuture<AsyncModbusWriteResult> result = new CompletableFuture<>();
            queue.add(new WriteQueue.Step() {
                @Override
                public @Nullable Future<?> submit() {
                    return submitRawWrite(queue, write, result);
                }

                @Override
                public void discard() {
                    result.completeExceptionally(new IllegalStateException("Write interrupted before a response"));
                }
            });
            // Deliver to callers off the transport thread and outside the queue and plan locks.
            return result.whenCompleteAsync((response, error) -> {
                if (error != null) {
                    logger.debug("{}: raw write at {} failed: {}", thing.getUID(), write.getReference(),
                            error.getMessage());
                }
            }, scheduler);
        }
    }

    boolean canWriteRaw(WriteQueue queue) {
        ThingStatus status = thing.getStatus();
        // Each initialization owns a new WriteQueue. Ignore requests from a previous initialization.
        return plan != null && queue.equals(writeQueue)
                && (status == ThingStatus.ONLINE || status == ThingStatus.UNKNOWN);
    }

    @Nullable
    private Future<?> submitRawWrite(WriteQueue queue, ModbusWriteRequestBlueprint write,
            CompletableFuture<AsyncModbusWriteResult> result) {
        if (!canWriteRaw(queue)) {
            writeErrors.incrementAndGet();
            result.completeExceptionally(new IllegalStateException("Generic Thing unavailable"));
            return null;
        }
        try {
            return submitOneTimeWrite(write, r -> finishWrite(queue, null, () -> {
                writes.incrementAndGet();
                result.complete(r);
            }), f -> finishWrite(queue, null, () -> {
                writeErrors.incrementAndGet();
                result.completeExceptionally(f.getCause());
            }));
        } catch (RuntimeException e) {
            writeErrors.incrementAndGet();
            result.completeExceptionally(e);
            return null;
        }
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

    void handleCommand(ChannelInfo ci, Command command) {
        ChannelUID channelUID = ci.uid();
        if (command instanceof RefreshType) {
            refresh(ci);
            return;
        }
        cancelSettlement(channelUID.getId());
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
            PendingWrite pending = ci.cfg().writeSettleTime.signum() > 0 && ci.writeMode() != WriteMode.ONLY
                    ? new PendingWrite()
                    : null;
            if (pending != null) {
                pendingWrites.put(channelUID.getId(), pending);
            }
            BitField part = ci.writeBits();
            WriteQueue.Step next;
            Predicate<AsyncModbusReadResult> matches;
            if (part != null) {
                next = fieldWrite(ci, queue, part, raw, command, pending);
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
                matches = ci.separateCommand() ? r -> holdsCommand(ci, r, command)
                        : r -> r.getBits().orElseThrow().getBit(ci.start() - r.getRequest().getReference()) == value;
                next = () -> submitWrite(ci, queue, write, pending, matches);
            } else {
                Integer factor = ci.cfg().registerFactor;
                byte[] value = factor != null ? ValueCodec.encodeWithFactor(raw, factor, ci.type().registers)
                        : ValueCodec.encodeRaw(raw, ci.type());
                ModbusWriteRequestBlueprint write = registerWrite(ci, value);
                matches = ci.separateCommand() ? r -> holdsCommand(ci, r, command)
                        : r -> Arrays.equals(ChannelValues.valueBytes(ci, r.getRequest().getReference(), r), value);
                next = () -> submitWrite(ci, queue, write, pending, matches);
            }
            queue.add(onChange
                    ? () -> readThenWrite(ci, queue, pending, readRequest(ci), r -> matches.test(r) ? null : next, next)
                    : next);
        } catch (IllegalArgumentException | ArithmeticException e) {
            logger.warn("{}: cannot write {}: {}", channelUID, command, e.getMessage());
            cancelSettlement(channelUID.getId());
            writeFailed(ci);
        }
    }

    /** Reads the destination registers just before updating the selected bits, even for write-only channels. */
    WriteQueue.Step fieldWrite(ChannelInfo ci, WriteQueue queue, BitField part, BigDecimal raw, Command command,
            @Nullable PendingWrite pending) {
        BigInteger content = ci.commandBits() != null || ci.bits() != null ? ValueCodec.encodeBits(raw, part)
                : ValueCodec.rawUnsigned(ValueCodec.encodeRaw(raw, ci.type()));
        ModbusReadRequestBlueprint target = new ModbusReadRequestBlueprint(slaveId,
                ChannelInfo.functionCode(ci.commandType()), ci.commandStart(), ci.type().registers, config.maxTries);
        return () -> readThenWrite(ci, queue, pending, target, r -> {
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
            Predicate<AsyncModbusReadResult> matches = ci.separateCommand() || ci.commandBits() != null
                    ? read -> holdsCommand(ci, read, command)
                    : read -> ValueCodec
                            .decodeBits(ChannelValues.valueBytes(ci, read.getRequest().getReference(), read), part)
                            .equals(content);
            return () -> submitWrite(ci, queue, write, pending, matches);
        }, null);
    }

    /**
     * Reads the state or the command registers while keeping this write at the front of the queue.
     *
     * @param decide returns the next step, or null if the device already holds the value
     * @param ifUnreadable continue after a failed comparison, but never after a failed read-modify-write read
     */
    @Nullable
    Future<?> readThenWrite(ChannelInfo ci, WriteQueue queue, @Nullable PendingWrite pending,
            ModbusReadRequestBlueprint request, Function<AsyncModbusReadResult, WriteQueue.@Nullable Step> decide,
            WriteQueue.@Nullable Step ifUnreadable) {
        if (planOf(ci) == null) {
            return null;
        }
        try {
            return submitOneTimePoll(request, r -> completeStep(queue, ci, () -> {
                WriteQueue.Step next;
                try {
                    next = decide.apply(r);
                } catch (IllegalArgumentException | NoSuchElementException | IndexOutOfBoundsException e) {
                    notWritten(ci, pending, e);
                    return null;
                }
                if (next == null) {
                    if (pending != null && pendingWrites.remove(ci.uid().getId(), pending)) {
                        // This comparison read already contains the requested state.
                        acceptRead(ci, ci.start(), r);
                    }
                    writesSkipped.incrementAndGet();
                    logger.debug("{}: device already holds the value, write skipped", ci.uid());
                }
                return next;
            }), f -> completeStep(queue, ci, () -> {
                if (ifUnreadable == null) {
                    notWritten(ci, pending, f.getCause());
                }
                return ifUnreadable;
            }));
        } catch (IllegalStateException e) {
            notWritten(ci, pending, e);
            return null;
        }
    }

    @Nullable
    Future<?> submitWrite(ChannelInfo ci, WriteQueue queue, ModbusWriteRequestBlueprint write,
            @Nullable PendingWrite pending, Predicate<AsyncModbusReadResult> matches) {
        if (planOf(ci) == null) {
            return null;
        }
        try {
            return submitOneTimeWrite(write, r -> finishWrite(queue, ci, () -> {
                writes.incrementAndGet();
                settle(ci, pending, matches);
                stamp(ci, Event.WRITE_SUCCESS);
                if (ci.cfg().verify) {
                    scheduleVerify(ci);
                }
            }), f -> finishWrite(queue, ci, () -> notWritten(ci, pending, f.getCause())));
        } catch (IllegalStateException e) {
            // the bridge is gone
            notWritten(ci, pending, e);
            return null;
        }
    }

    /**
     * The queue belongs to one initialization. A re-plan keeps that queue, but may replace individual channels.
     * Retire a replaced channel's pending step without publishing results or continuing a read-modify-write.
     * Raw writes belong to the queue alone. All queue transitions take the plan lock before the queue lock.
     */
    void completeStep(WriteQueue queue, @Nullable ChannelInfo ci, Supplier<WriteQueue.@Nullable Step> result) {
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

    void finishWrite(WriteQueue queue, @Nullable ChannelInfo ci, Runnable result) {
        completeStep(queue, ci, () -> {
            result.run();
            return null;
        });
    }

    void notWritten(ChannelInfo ci, @Nullable PendingWrite pending, Exception cause) {
        pendingWrites.remove(ci.uid().getId(), pending);
        logger.debug("{}: not written: {}", ci.uid(), cause.getMessage());
        writeFailed(ci);
    }

    /** Takes the command back from the item by posting the last known value. */
    void writeFailed(ChannelInfo ci) {
        writeErrors.incrementAndGet();
        stamp(ci, Event.WRITE_ERROR);
        repeatState(ci.uid());
    }

    void scheduleVerify(ChannelInfo ci) {
        verifyJobs.removeIf(Future::isDone);
        verifyJobs.add(
                scheduler.schedule(() -> refresh(ci), ChannelInfo.millis(ci.cfg().verifyDelay), TimeUnit.MILLISECONDS));
    }

    /** Uses function 6 for one register and 16 for several. */
    ModbusWriteRequestBlueprint registerWrite(ChannelInfo ci, byte[] value) {
        int[] words = ValueCodec.toRegisters(ValueCodec.applySwap(value, ci.swap()));
        return new ModbusWriteRegisterRequestBlueprint(slaveId, ci.commandStart(), new ModbusRegisterArray(words),
                words.length > 1 || config.writeMultiple, writeTries());
    }

    /**
     * Whether the state already shows the command for a separate command address or field, where the raw values
     * of state and command can differ.
     */
    boolean holdsCommand(ChannelInfo ci, AsyncModbusReadResult result, Command command) {
        State state = decodeOrUndef(ci, result.getRequest().getReference(), result);
        if (command instanceof OnOffType) {
            return state.equals(command);
        }
        BigDecimal current = state instanceof QuantityType<?> quantity ? quantity.toBigDecimal()
                : state instanceof DecimalType decimal ? decimal.toBigDecimal() : null;
        return current != null && current.compareTo(ChannelValues.commandValue(ci, command)) == 0;
    }
}

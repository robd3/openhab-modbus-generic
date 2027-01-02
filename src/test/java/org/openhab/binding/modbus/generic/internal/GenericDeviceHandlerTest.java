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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.config.core.validation.ConfigValidationException;
import org.openhab.core.io.transport.modbus.AsyncModbusFailure;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.AsyncModbusWriteResult;
import org.openhab.core.io.transport.modbus.BitArray;
import org.openhab.core.io.transport.modbus.ModbusFailureCallback;
import org.openhab.core.io.transport.modbus.ModbusReadCallback;
import org.openhab.core.io.transport.modbus.ModbusReadFunctionCode;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.ModbusResponse;
import org.openhab.core.io.transport.modbus.ModbusWriteCallback;
import org.openhab.core.io.transport.modbus.ModbusWriteCoilRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteFunctionCode;
import org.openhab.core.io.transport.modbus.ModbusWriteRegisterRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRequestBlueprint;
import org.openhab.core.io.transport.modbus.exception.ModbusSlaveErrorResponseException;
import org.openhab.core.io.transport.modbus.exception.ModbusSlaveIOException;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.IncreaseDecreaseType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.types.UpDownType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.binding.generic.ChannelTransformation;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.StateDescriptionFragment;
import org.openhab.core.types.UnDefType;

/**
 * Tests the handler against a recorded Modbus interface: planning, decoding, adaptive splitting, write modes and
 * the lifecycle.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
class GenericDeviceHandlerTest {

    private static final ThingUID THING_UID = new ThingUID(GenericBindingConstants.THING_TYPE_GENERIC, "test");
    private static final long TIMEOUT_MS = 5000;
    /** Longer than the handler waits for more link changes. */
    private static final long REPLAN_MS = 2500;

    record Poll(ModbusReadRequestBlueprint request, ModbusReadCallback callback,
            ModbusFailureCallback<ModbusReadRequestBlueprint> failure) {
    }

    record Write(ModbusWriteRequestBlueprint request, ModbusWriteCallback callback,
            ModbusFailureCallback<ModbusWriteRequestBlueprint> failure) {
        int address() {
            return request.getReference();
        }

        int register(int index) {
            return ((ModbusWriteRegisterRequestBlueprint) request).getRegisters().getRegister(index);
        }

        void succeed() {
            callback.handle(new AsyncModbusWriteResult(request, mock(ModbusResponse.class)));
        }
    }

    /** Handler that records the Modbus requests instead of sending them to a bridge. */
    static class RecordingHandler extends GenericDeviceHandler {
        final Map<Integer, Long> periods = new ConcurrentHashMap<>();
        final List<Poll> polls = new CopyOnWriteArrayList<>();
        final List<Poll> unregistered = new CopyOnWriteArrayList<>();
        final List<Poll> oneTimePolls = new CopyOnWriteArrayList<>();
        final List<Write> writes = new CopyOnWriteArrayList<>();
        final Map<ScheduledFuture<?>, Poll> tasks = new ConcurrentHashMap<>();

        RecordingHandler(Thing thing) {
            super(thing, new GenericStateDescriptionProvider());
        }

        @Override
        public int getSlaveId() {
            return 1;
        }

        @Override
        ScheduledFuture<?> startPoll(ModbusReadRequestBlueprint request, long periodMs, long delayMs,
                ModbusReadCallback resultCallback, ModbusFailureCallback<ModbusReadRequestBlueprint> failureCallback) {
            periods.put(request.getReference(), periodMs);
            Poll poll = new Poll(request, resultCallback, failureCallback);
            polls.add(poll);
            ScheduledFuture<?> task = mock(ScheduledFuture.class);
            tasks.put(task, poll);
            return task;
        }

        @Override
        void stopPoll(ScheduledFuture<?> task) {
            Poll poll = tasks.remove(task);
            if (poll != null) {
                polls.remove(poll);
                unregistered.add(poll);
            }
        }

        @Override
        public Future<?> submitOneTimePoll(ModbusReadRequestBlueprint request, ModbusReadCallback resultCallback,
                ModbusFailureCallback<ModbusReadRequestBlueprint> failureCallback) {
            oneTimePolls.add(new Poll(request, resultCallback, failureCallback));
            return new CompletableFuture<>();
        }

        @Override
        public Future<?> submitOneTimeWrite(ModbusWriteRequestBlueprint request, ModbusWriteCallback resultCallback,
                ModbusFailureCallback<ModbusWriteRequestBlueprint> failureCallback) {
            writes.add(new Write(request, resultCallback, failureCallback));
            return new CompletableFuture<>();
        }
    }

    private final ThingHandlerCallback callback = mock(ThingHandlerCallback.class);
    private @Nullable RecordingHandler handler;

    @AfterEach
    void tearDown() {
        RecordingHandler h = handler;
        if (h != null) {
            h.dispose();
        }
    }

    private static Channel channel(String id, String kind, Map<String, Object> config) {
        String itemType = kind.substring(0, 1).toUpperCase(Locale.ROOT) + kind.substring(1);
        return ChannelBuilder.create(new ChannelUID(THING_UID, id), itemType)
                .withType(new ChannelTypeUID("modbus", kind)).withConfiguration(new Configuration(config)).build();
    }

    private RecordingHandler start(Map<String, Object> thingConfig, Channel... channels) {
        return start(thing(thingConfig, channels));
    }

    private static Thing thing(Map<String, Object> thingConfig, Channel... channels) {
        return ThingBuilder.create(GenericBindingConstants.THING_TYPE_GENERIC, THING_UID)
                .withConfiguration(new Configuration(thingConfig)).withChannels(channels).build();
    }

    private RecordingHandler start(Thing thing) {
        RecordingHandler h = new RecordingHandler(thing);
        handler = h;
        when(callback.isChannelLinked(any())).thenReturn(true);
        connect(h);
        return h;
    }

    private void connect(RecordingHandler h) {
        doAnswer(inv -> {
            inv.<Thing> getArgument(0).setStatusInfo(inv.getArgument(1));
            return null;
        }).when(callback).statusUpdated(any(), any());
        h.setCallback(callback);
        h.modbusInitialize();
    }

    private static AsyncModbusReadResult registers(ModbusReadRequestBlueprint request, int... values) {
        return new AsyncModbusReadResult(request, new ModbusRegisterArray(values));
    }

    @Test
    void mergesNeighboursIntoOneRequestAndDecodes() {
        RecordingHandler h = start(Map.of(),
                channel("soc", "number", Map.of("address", 100, "dataType", "uint16", "unit", "%")),
                channel("temp", "number",
                        Map.of("address", 101, "dataType", "int16", "scale", new BigDecimal("0.1"), "unit", "°C")));

        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, poll.request().getFunctionCode());
        assertEquals(100, poll.request().getReference());
        assertEquals(2, poll.request().getDataLength());

        poll.callback().handle(registers(poll.request(), 55, 0xFFF6));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "soc")), eq(QuantityType.valueOf("55 %")));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "temp")),
                eq(new QuantityType<>(new BigDecimal("-1"), SIUnits.CELSIUS)));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
    }

    @Test
    void registersFractionalSecondsAsMilliseconds() {
        RecordingHandler h = start(Map.of("scanInterval", new BigDecimal("0.125")),
                channel("normal", "number", Map.of("address", 1)),
                channel("fast", "number", Map.of("address", 2, "scanInterval", new BigDecimal("0.010"))),
                channel("tooFast", "number", Map.of("address", 3, "scanInterval", new BigDecimal("0.009"))),
                channel("fraction", "number", Map.of("address", 4, "scanInterval", new BigDecimal("0.0109"))));
        assertEquals(3, h.polls.size());
        assertEquals(125L, h.periods.get(1));
        assertEquals(10L, h.periods.get(2));
        assertEquals(10L, h.periods.get(4));
        assertFalse(h.periods.containsKey(3));
    }

    @Test
    void pollsLinkedChannelsOnly() {
        Channel linked = channel("a", "number", Map.of("address", 10));
        Channel unlinked = channel("b", "number", Map.of("address", 20));
        when(callback.isChannelLinked(unlinked.getUID())).thenReturn(false);
        Thing thing = ThingBuilder.create(GenericBindingConstants.THING_TYPE_GENERIC, THING_UID)
                .withChannels(linked, unlinked).build();
        RecordingHandler h = new RecordingHandler(thing);
        handler = h;
        when(callback.isChannelLinked(linked.getUID())).thenReturn(true);
        h.setCallback(callback);
        h.modbusInitialize();

        assertEquals(1, h.polls.size());
        assertEquals(10, h.polls.getFirst().request().getReference());
    }

    @Test
    void readsFirmwareBytesAndLowWordFirstCounterInOneRequest() {
        RecordingHandler h = start(Map.of("scanInterval", 5, "addressing", 0),
                channel("minor", "number", Map.of("address", 100, "dataType", "uint8")),
                channel("major", "number", Map.of("address", 100, "dataType", "uint8", "swap", "byte")),
                channel("pulses", "number", Map.of("address", 101, "dataType", "uint32", "swap", "word")));
        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, poll.request().getFunctionCode());
        assertEquals(100, poll.request().getReference());
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 0x1234, 2, 1));
        verifyPosted("major", 18, 1);
        verifyPosted("minor", 52, 1);
        verifyPosted("pulses", 65538, 1);
        assertTrue(h.writes.isEmpty());
    }

    @Test
    void rejectsInvalidWriteSettleTime() {
        RecordingHandler h = start(Map.of(), channel("negative", "number", Map.of("address", 1, "writeSettleTime", -1)),
                channel("fraction", "number", Map.of("address", 2, "writeSettleTime", new BigDecimal("0.0001"))),
                channel("overflow", "number", Map.of("address", 3, "writeSettleTime", Long.MAX_VALUE)));
        assertTrue(h.polls.isEmpty());
        assertTrue(h.getThing().getStatusInfo().toString().contains("writeSettleTime"));
    }

    @Test
    void settlingEndsOnTheFirstChangedValueEvenWhenItDoesNotMatchTheCommand() {
        RecordingHandler h = start(Map.of(), channel("neighbor", "number", Map.of("address", 10)), channel("limit",
                "number", Map.of("address", 11, "scale", 2, "write", "always", "writeSettleTime", 60)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0, 25));
        command(h, "limit", "80");
        poll.callback().handle(registers(poll.request(), 1, 25));
        h.writes.getFirst().succeed();
        Future<?> expiry = Objects.requireNonNull(h.pendingWrites.get("limit").expiry);
        poll.callback().handle(registers(poll.request(), 2, 25));
        verifyPosted("neighbor", 2, 1);
        verifyPosted("limit", 50, 1);
        h.handleCommand(new ChannelUID(THING_UID, "limit"), RefreshType.REFRESH);
        answerRead(h, 0, 30);
        verifyPosted("limit", 60, 1);
        assertTrue(expiry.isCancelled());
        assertTrue(h.pendingWrites.isEmpty());
        poll.callback().handle(registers(poll.request(), 3, 25));
        verifyPosted("limit", 50, 2);
    }

    @Test
    void firstReadingWithoutAPreviousValueIsPublished() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 10, "write", "always", "writeSettleTime", 60)));
        Poll poll = h.polls.getFirst();
        command(h, "a", "80");
        h.writes.getFirst().succeed();
        poll.callback().handle(registers(poll.request(), 50));
        verifyPosted("a", 50, 1);
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void changedReadingWhileQueuedEndsTheWaitBeforeAcknowledgement() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 10, "write", "always", "writeSettleTime", 60)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 50));
        command(h, "a", "80");
        poll.callback().handle(registers(poll.request(), 60));
        verifyPosted("a", 60, 1);
        h.writes.getFirst().succeed();
        assertTrue(h.pendingWrites.isEmpty());
        poll.callback().handle(registers(poll.request(), 50));
        verifyPosted("a", 50, 2);
    }

    @Test
    void matchingEncodedCommandEndsTheWaitEvenWhenTheReadingIsUnchanged() {
        RecordingHandler h = start(Map.of(), channel("limit", "number",
                Map.of("address", 10, "scale", 2, "write", "always", "writeSettleTime", 60)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 41));
        command(h, "limit", "81");
        h.writes.getFirst().succeed();
        poll.callback().handle(registers(poll.request(), 41));
        verifyPosted("limit", 82, 2);
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void settlementExpiresWithOneReadEvenWithoutPeriodicPolling() {
        RecordingHandler h = start(Map.of(), channel("limit", "number", Map.of("address", 10, "scanInterval", 0,
                "write", "always", "writeSettleTime", new BigDecimal("0.05"))));
        answerRead(h, 0, 5);
        command(h, "limit", "10");
        h.writes.getFirst().succeed();
        waitFor(() -> h.oneTimePolls.size() == 2);
        answerRead(h, 1, 5);
        verifyPosted("limit", 5, 2);
        assertEquals(1, h.writes.size());
    }

    @Test
    void newerCommandSupersedesAnOutstandingWriteAndItsTimer() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 10, "write", "always", "writeSettleTime", 60)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 3));
        command(h, "a", "1");
        command(h, "a", "2");
        h.writes.getFirst().succeed();
        poll.callback().handle(registers(poll.request(), 3));
        verifyPosted("a", 3, 1);
        h.writes.get(1).succeed();
        poll.callback().handle(registers(poll.request(), 3));
        verifyPosted("a", 3, 1);
        command(h, "a", "4");
        Write write = h.writes.get(2);
        write.failure().handle(new AsyncModbusFailure<>(write.request(), new ModbusSlaveIOException()));
        poll.callback().handle(registers(poll.request(), 1));
        verifyPosted("a", 1, 1);
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void pollCannotUndoACommandQueuedBehindAnotherChannel() {
        RecordingHandler h = start(Map.of(), channel("first", "number", Map.of("address", 1, "write", "always")),
                channel("second", "number", Map.of("address", 2, "write", "always", "writeSettleTime", 5)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0, 42));
        command(h, "first", "10");
        command(h, "second", "80");
        assertEquals(1, h.writes.size());
        poll.callback().handle(registers(poll.request(), 10, 42));
        verifyPosted("first", 10, 1);
        verifyPosted("second", 42, 1);
        h.writes.getFirst().succeed();
        h.writes.get(1).succeed();
        poll.callback().handle(registers(poll.request(), 10, 80));
        verifyPosted("second", 80, 1);
    }

    @Test
    void settlingIgnoresUnrelatedBitsAndNeverHidesInvalidValues() {
        RecordingHandler h = start(Map.of(), channel("mode", "number", Map.of("address", 10, "write", "always", "bit",
                4, "bitLength", 2, "writeSettleTime", 60, "nanValue", "3")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x10));
        command(h, "mode", "2");
        answerRead(h, 0, 0);
        h.writes.getFirst().succeed();
        poll.callback().handle(registers(poll.request(), 0x11));
        verifyPosted("mode", 1, 1);
        assertFalse(h.pendingWrites.isEmpty());
        poll.callback().handle(registers(poll.request(), 0x21));
        verifyPosted("mode", 2, 1);
        command(h, "mode", "1");
        answerRead(h, 1, 0x21);
        h.writes.get(1).succeed();
        poll.callback().handle(registers(poll.request(), 0x31));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(UnDefType.UNDEF));
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void skippedWritesAndDisposalLeaveNoSettlement() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 10, "write", "on-change", "writeSettleTime", 60)));
        command(h, "a", "5");
        answerRead(h, 0, 5);
        verifyPosted("a", 5, 1);
        assertTrue(h.pendingWrites.isEmpty());
        assertTrue(h.writes.isEmpty());
        command(h, "a", "8");
        answerRead(h, 1, 5);
        h.writes.getFirst().succeed();
        Future<?> expiry = Objects.requireNonNull(h.pendingWrites.get("a").expiry);
        h.dispose();
        assertTrue(expiry.isCancelled());
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void settleTimeDefaultsToZero() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 10, "write", "always")));
        command(h, "a", "7");
        h.writes.getFirst().succeed();
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 2));
        verifyPosted("a", 2, 1);
        assertTrue(h.pendingWrites.isEmpty());
    }

    @Test
    void invalidChannelIsReportedAndOthersArePolled() {
        RecordingHandler h = start(Map.of(), channel("good", "number", Map.of("address", 1)),
                channel("bad", "number", Map.of("dataType", "int16")));

        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        ThingStatusInfo status = h.getThing().getStatusInfo();
        assertEquals(ThingStatus.ONLINE, status.getStatus());
        assertTrue(String.valueOf(status.getDescription()).contains("bad: address missing"));
    }

    @Test
    void rejectsReadsPastTheLastRegister() {
        RecordingHandler h = start(Map.of(), channel("last", "number", Map.of("address", 65535)),
                channel("wide", "number", Map.of("address", 65535, "dataType", "int32")),
                channel("text", "string", Map.of("address", 65534, "dataType", "string", "count", 3)));

        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        assertEquals(65535, poll.request().getReference());
        assertEquals(1, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 42));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wide: read extends beyond address 65535"), description);
        assertTrue(description.contains("text: read extends beyond address 65535"), description);
    }

    @Test
    void allowsOneBasedReadEndingAtTheLastRegister() {
        RecordingHandler h = start(Map.of("addressing", 1),
                channel("wide", "number", Map.of("address", 65535, "dataType", "int32")));

        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        assertEquals(65534, poll.request().getReference());
        assertEquals(2, poll.request().getDataLength());
    }

    @Test
    void wrongOptionsAreReportedByName() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "dataType", "int17")),
                channel("b", "string", Map.of("address", 1, "dataType", "string", "count", 126)));
        ThingStatusInfo status = h.getThing().getStatusInfo();
        assertEquals(ThingStatus.OFFLINE, status.getStatus());
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, status.getStatusDetail());
        assertTrue(String.valueOf(status.getDescription()).contains("a: unknown dataType int17"));
        assertTrue(String.valueOf(status.getDescription()).contains("b: count is above 125"));
    }

    @Test
    void wrongThingOptionTakesTheThingOffline() {
        RecordingHandler h = start(Map.of("blocks", "automatic"), channel("a", "number", Map.of("address", 1)));
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, h.getThing().getStatusInfo().getStatusDetail());
        assertTrue(h.polls.isEmpty());
    }

    @Test
    void unexpectedValuesAreShownInTheStatus() {
        RecordingHandler h = start(Map.of(),
                channel("controller", "number", Map.of("address", 1, "expect", "390, 391,449")),
                channel("outdoor", "number", Map.of("address", 2, "scale", 0.1, "unit", "°C", "nanValue", "0x8000",
                        "expectAvailable", true)),
                channel("mode", "contact", Map.of("address", 3, "bit", 0, "expect", "OPEN")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 449, 66, 1));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertNull(h.getThing().getStatusInfo().getDescription());

        poll.callback().handle(registers(poll.request(), 450, 0x8000, 0));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("status.unexpected-values"), description);
        assertTrue(description.contains("controller: 450 not in 390/391/449"), description);
        assertTrue(description.contains("outdoor: no value"), description);
        assertTrue(description.contains("mode: CLOSED not in OPEN"), description);

        poll.callback().handle(registers(poll.request(), 390, 70, 1));
        assertNull(h.getThing().getStatusInfo().getDescription());
    }

    @Test
    void statisticsChannelsAreNoRegisters() {
        Channel reads = ChannelBuilder.create(new ChannelUID(THING_UID, "reads"), "Number")
                .withType(new ChannelTypeUID("modbus", "counter")).build();
        RecordingHandler h = start(Map.of(), reads, channel("a", "number", Map.of("address", 1)));
        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertNull(h.getThing().getStatusInfo().getDescription());
    }

    @Test
    void illegalDataAddressSplitsTheBlock() {
        RecordingHandler h = start(Map.of("maxGap", 10), channel("a", "number", Map.of("address", 100)),
                channel("b", "number", Map.of("address", 105)));
        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();

        ModbusSlaveErrorResponseException error = mock(ModbusSlaveErrorResponseException.class);
        when(error.getExceptionCode()).thenReturn(ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS);
        poll.failure().handle(new AsyncModbusFailure<>(poll.request(), error));

        verify(callback, timeout(TIMEOUT_MS).atLeastOnce()).thingUpdated(argThat(
                t -> "holding:105".equals(t.getProperties().get(GenericBindingConstants.PROPERTY_SPLIT_POINTS))));
        waitFor(() -> h.polls.size() == 2);
        assertTrue(h.unregistered.contains(poll));
    }

    @Test
    void restoredSplitProtectsAnUnlinkedGap() {
        Thing device = thing(Map.of("maxGap", 4), channel("first", "number", Map.of("address", 10)),
                channel("last", "number", Map.of("address", 14)));
        device.setProperty(GenericBindingConstants.PROPERTY_SPLIT_POINTS, "holding:12");
        RecordingHandler h = start(device);
        assertEquals(2, h.polls.size());
        assertEquals(1, pollAt(h, 10).request().getDataLength());
        assertEquals(1, pollAt(h, 14).request().getDataLength());
    }

    @Test
    void onChangeSkipsValuesTheRegisterAlreadyHolds() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 200, "dataType", "uint16", "write", "on-change")));
        command(h, "a", "7");
        answerRead(h, 0, 7);
        assertTrue(h.writes.isEmpty());

        command(h, "a", "7");
        answerRead(h, 1, 0);
        Write write = h.writes.getFirst();
        assertEquals(ModbusWriteFunctionCode.WRITE_SINGLE_REGISTER, write.request().getFunctionCode());
        assertEquals(200, write.address());
        assertEquals(7, write.register(0));
    }

    @Test
    void onChangeWritesARegisterThatCannotBeRead() {
        RecordingHandler h = start(Map.of(),
                channel("a", "number", Map.of("address", 200, "dataType", "uint16", "write", "on-change")));
        command(h, "a", "7");
        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());
        assertEquals(7, h.writes.getFirst().register(0));
    }

    @Test
    void onChangeOfACoil() {
        RecordingHandler h = start(Map.of(),
                channel("coil", "switch", Map.of("address", 3, "inputType", "coil", "write", "on-change")));
        BitArray on = new BitArray(true);
        command(h, "coil", "ON");
        Poll read = h.oneTimePolls.getFirst();
        assertEquals(ModbusReadFunctionCode.READ_COILS, read.request().getFunctionCode());
        read.callback().handle(new AsyncModbusReadResult(read.request(), on));
        assertTrue(h.writes.isEmpty());

        command(h, "coil", "OFF");
        read = h.oneTimePolls.get(1);
        read.callback().handle(new AsyncModbusReadResult(read.request(), on));
        assertEquals(ModbusWriteFunctionCode.WRITE_COIL, h.writes.getFirst().request().getFunctionCode());
    }

    @Test
    void alwaysWritesScaledQuantityAndVerifies() {
        RecordingHandler h = start(Map.of(), channel("power", "number", Map.of("address", 300, "dataType", "int32",
                "scale", new BigDecimal("0.1"), "unit", "W", "write", "always", "verify", true)));

        h.handleCommand(new ChannelUID(THING_UID, "power"), QuantityType.valueOf("-0.1 kW"));
        Write write = h.writes.getFirst();
        ModbusWriteRegisterRequestBlueprint request = (ModbusWriteRegisterRequestBlueprint) write.request();
        assertEquals(ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS, request.getFunctionCode());
        assertEquals(0xFFFF, request.getRegisters().getRegister(0));
        assertEquals(0xFC18, request.getRegisters().getRegister(1));

        write.succeed();
        waitFor(() -> h.oneTimePolls.size() == 1);
        assertEquals(300, h.oneTimePolls.getFirst().request().getReference());
    }

    @Test
    void rejectsCommandsOutsideTheLimits() {
        RecordingHandler h = start(Map.of(), channel("setpoint", "number", Map.of("address", 400, "scale",
                new BigDecimal("0.1"), "unit", "°C", "min", 10, "max", new BigDecimal("30.5"), "write", "always")));
        ChannelUID uid = new ChannelUID(THING_UID, "setpoint");
        h.handleCommand(uid, QuantityType.valueOf("80 °C"));
        h.handleCommand(uid, QuantityType.valueOf("9.9 °C"));
        h.handleCommand(uid, QuantityType.valueOf("100 °F"));
        assertTrue(h.writes.isEmpty());

        h.handleCommand(uid, QuantityType.valueOf("30.5 °C"));
        h.handleCommand(uid, QuantityType.valueOf("50 °F"));
        h.writes.getFirst().succeed();
        waitFor(() -> h.writes.size() == 2);
        assertEquals(305, h.writes.getFirst().register(0));
        assertEquals(100, h.writes.get(1).register(0));
    }

    @Test
    void roundsCommandsToTheStep() {
        RecordingHandler h = start(Map.of(),
                channel("setpoint", "number", Map.of("address", 400, "scale", new BigDecimal("0.1"), "unit", "°C",
                        "min", 10, "max", 30, "step", new BigDecimal("0.5"), "write", "always")));
        ChannelUID uid = new ChannelUID(THING_UID, "setpoint");
        h.handleCommand(uid, QuantityType.valueOf("21.3 °C"));
        h.handleCommand(uid, QuantityType.valueOf("30.2 °C"));
        h.writes.getFirst().succeed();
        waitFor(() -> h.writes.size() == 2);
        assertEquals(215, h.writes.getFirst().register(0));
        assertEquals(300, h.writes.get(1).register(0));
    }

    @Test
    void stepCountsFromMinValue() {
        RegisterConfig rc = new RegisterConfig();
        rc.step = new BigDecimal("5");
        rc.min = new BigDecimal("2");
        assertEquals(new BigDecimal("12"), ChannelValues.roundToStep(rc, new BigDecimal("13.4")));
        rc.min = null;
        assertEquals(0, new BigDecimal("15").compareTo(ChannelValues.roundToStep(rc, new BigDecimal("13.4"))));
        StateDescriptionFragment fragment = ChannelValues.stateDescription(rc, Map.<BigDecimal, String> of());
        assertNotNull(fragment);
        assertEquals(new BigDecimal("5"), fragment.getStep());
        assertNull(fragment.getMinimum());
        assertNull(ChannelValues.stateDescription(new RegisterConfig(), Map.<BigDecimal, String> of()));
    }

    @Test
    void rejectsAStepBelowZero() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "step", -1)));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("step must be above 0"), description);
    }

    @Test
    void optionsKeepTheNumberAndLimitCommands() {
        String options = "1=Standby, 3=Comfort, 4=Eco, 5";
        RecordingHandler h = start(Map.of(),
                channel("mode", "number", Map.of("address", 1, "write", "always", "options", options)),
                channel("text", "string", Map.of("address", 1, "write", "always", "options", options)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 3));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(new DecimalType(3)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "text")), eq(new StringType("3")));

        command(h, "mode", "2");
        h.handleCommand(new ChannelUID(THING_UID, "text"), new StringType("Eco"));
        h.handleCommand(new ChannelUID(THING_UID, "mode"), IncreaseDecreaseType.INCREASE);
        assertTrue(h.writes.isEmpty());
        assertTrue(h.oneTimePolls.isEmpty());

        command(h, "mode", "4");
        command(h, "mode", "5");
        h.writes.getFirst().succeed();
        waitFor(() -> h.writes.size() == 2);
        assertEquals(4, h.writes.getFirst().register(0));
        assertEquals(5, h.writes.get(1).register(0));
    }

    @Test
    void parsesOptions() {
        Map<BigDecimal, String> options = ChannelInfo.parseOptions("0=Off, 1.50 = Half ,10");
        assertEquals(List.of("Off", "Half", "10"), List.copyOf(options.values()));
        assertEquals("Half", options.get(new BigDecimal("1.5")));
        assertThrows(IllegalArgumentException.class, () -> ChannelInfo.parseOptions("on=1"));
        assertThrows(IllegalArgumentException.class, () -> ChannelInfo.parseOptions("1=a,1.0=b"));
        StateDescriptionFragment fragment = ChannelValues.stateDescription(new RegisterConfig(), options);
        assertNotNull(fragment);
        assertEquals("10", fragment.getOptions().get(2).getValue());
    }

    @Test
    void combinesRegistersWithAFactor() {
        RecordingHandler h = start(Map.of(),
                channel("total", "number",
                        Map.of("address", 1, "dataType", "uint32", "swap", "word", "registerFactor", 1000, "unit",
                                "kWh", "write", "always")),
                channel("wrong", "number", Map.of("address", 5, "dataType", "int32", "registerFactor", 1000)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 345, 12));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "total")), eq(QuantityType.valueOf("12345 kWh")));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wrong: registerFactor needs dataType uint32 or uint64"), description);

        h.handleCommand(new ChannelUID(THING_UID, "total"), QuantityType.valueOf("20.5 MWh"));
        Write write = h.writes.getFirst();
        assertEquals(500, write.register(0));
        assertEquals(20, write.register(1));
    }

    private static void command(RecordingHandler h, String channel, String command) {
        h.handleCommand(new ChannelUID(THING_UID, channel), switch (command) {
            case "ON", "OFF" -> OnOffType.valueOf(command);
            case "UP", "DOWN" -> UpDownType.valueOf(command);
            default -> new DecimalType(command);
        });
    }

    /** Answers the read that precedes the write of a few bits. */
    private static void answerRead(RecordingHandler h, int index, int... values) {
        Poll read = h.oneTimePolls.get(index);
        read.callback().handle(registers(read.request(), values));
    }

    @Test
    void readsBitRanges() {
        RecordingHandler h = start(Map.of(),
                channel("mode", "number", Map.of("address", 10, "bit", 12, "bitLength", 4)),
                channel("minute", "number", Map.of("address", 10, "bit", 0, "bitLength", 8)),
                channel("alarm", "contact", Map.of("address", 10, "bit", 11)),
                channel("top", "switch", Map.of("address", 10, "bit", 15)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0xA83B));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(new DecimalType(10)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "minute")), eq(new DecimalType(59)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "alarm")), eq(OpenClosedType.OPEN));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "top")), eq(OnOffType.ON));
    }

    @Test
    void writingBitsKeepsTheOthers() {
        RecordingHandler h = start(Map.of(),
                channel("reset", "switch", Map.of("address", 10, "bit", 0, "write", "always")),
                channel("mode", "number", Map.of("address", 10, "bit", 12, "bitLength", 4, "write", "always")));

        command(h, "reset", "ON");
        assertTrue(h.writes.isEmpty());
        assertEquals(10, h.oneTimePolls.getFirst().request().getReference());
        answerRead(h, 0, 0x3AB0);
        assertEquals(ModbusWriteFunctionCode.WRITE_SINGLE_REGISTER, h.writes.getFirst().request().getFunctionCode());
        assertEquals(0x3AB1, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();

        command(h, "mode", "5");
        answerRead(h, 1, 0x3AB1);
        assertEquals(0x5AB1, h.writes.get(1).register(0));
        h.writes.get(1).succeed();

        command(h, "mode", "16");
        assertEquals(2, h.oneTimePolls.size());
        assertEquals(2, h.writes.size());
    }

    @Test
    void writesOfOneRegisterDoNotOvertakeEachOther() {
        RecordingHandler h = start(Map.of(),
                channel("bit0", "switch", Map.of("address", 10, "bit", 0, "write", "always")),
                channel("bit1", "switch", Map.of("address", 10, "bit", 1, "write", "always")),
                channel("whole", "number", Map.of("address", 10, "dataType", "uint16", "write", "always")));
        command(h, "bit0", "ON");
        command(h, "bit1", "ON");
        command(h, "whole", "8");

        assertEquals(1, h.oneTimePolls.size());
        answerRead(h, 0, 0);
        assertEquals(1, h.oneTimePolls.size());
        assertEquals(1, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();

        assertEquals(1, h.writes.size());
        answerRead(h, 1, 1);
        assertEquals(3, h.writes.get(1).register(0));
        h.writes.get(1).succeed();

        assertEquals(8, h.writes.get(2).register(0));
    }

    @Test
    void failedReadWritesNothingAndLetsTheNextWritePass() {
        RecordingHandler h = start(Map.of(),
                channel("bit", "switch", Map.of("address", 10, "bit", 0, "write", "always")),
                channel("other", "number", Map.of("address", 11, "write", "always")));
        command(h, "bit", "ON");
        command(h, "other", "7");
        assertTrue(h.writes.isEmpty());

        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());

        assertEquals(1, h.writes.size());
        assertEquals(11, h.writes.getFirst().address());
    }

    @Test
    void unexpectedAnswerWritesNothingAndLetsTheNextWritePass() {
        RecordingHandler h = start(Map.of(),
                channel("bit", "switch", Map.of("address", 10, "bit", 0, "write", "always")),
                channel("other", "number", Map.of("address", 11, "write", "always")));
        command(h, "bit", "ON");
        command(h, "other", "7");

        Poll read = h.oneTimePolls.getFirst();
        read.callback().handle(new AsyncModbusReadResult(read.request(), new BitArray(true)));

        assertEquals(1, h.writes.size());
        assertEquals(11, h.writes.getFirst().address());
    }

    @Test
    void onChangeComparesBitsWithTheRegisterReadJustBefore() {
        RecordingHandler h = start(Map.of(),
                channel("bit", "switch", Map.of("address", 10, "bit", 2, "write", "on-change")));
        command(h, "bit", "ON");
        answerRead(h, 0, 0x0004);
        assertTrue(h.writes.isEmpty());

        command(h, "bit", "ON");
        answerRead(h, 1, 0x0000);
        assertEquals(4, h.writes.getFirst().register(0));
    }

    @Test
    void eightBitValuesKeepTheOtherHalfOfTheRegister() {
        RecordingHandler h = start(Map.of(),
                channel("low", "number", Map.of("address", 10, "dataType", "int8", "write", "always")), channel("high",
                        "number", Map.of("address", 10, "dataType", "uint8", "swap", "byte", "write", "always")));
        command(h, "low", "-2");
        answerRead(h, 0, 0x1234);
        assertEquals(0x12FE, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();

        command(h, "high", "200");
        answerRead(h, 1, 0x12FE);
        assertEquals(0xC8FE, h.writes.get(1).register(0));
    }

    @Test
    void bitsOfSwappedDoubleRegister() {
        RecordingHandler h = start(Map.of(), channel("bit17", "switch",
                Map.of("address", 10, "dataType", "uint32", "swap", "word", "bit", 17, "write", "always")));
        command(h, "bit17", "ON");
        answerRead(h, 0, 0x1111, 0x8000);

        Write write = h.writes.getFirst();
        assertEquals(ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS, write.request().getFunctionCode());
        assertEquals(0x1111, write.register(0));
        assertEquals(0x8002, write.register(1));
    }

    @Test
    void bitsOutsideOfTheValueAreReported() {
        RecordingHandler h = start(Map.of(), channel("good", "number", Map.of("address", 1)),
                channel("wide", "number", Map.of("address", 2, "bit", 12, "bitLength", 5)),
                channel("float", "switch", Map.of("address", 3, "dataType", "float32", "bit", 1)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));

        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wide: bit 12 with bitLength 5 is outside of int16"), description);
        assertTrue(description.contains("float: bit needs an integer dataType"), description);
    }

    @Test
    void hexUsesOnlyItsRegistersAndPreservesLeadingZeroes() {
        RecordingHandler h = start(Map.of("swap", "word"), channel("other", "number", Map.of("address", 9)),
                channel("record", "string", Map.of("address", 10, "dataType", "hex", "count", 2, "swap", "none")),
                channel("swapped", "string", Map.of("address", 10, "dataType", "hex", "count", 2)));
        Poll poll = h.polls.getFirst();
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 99, 1, 0xABCD));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "record")), eq(new StringType("0001ABCD")));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "swapped")), eq(new StringType("ABCD0001")));
        poll.callback().handle(registers(poll.request(), 99, 1));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "record")), eq(UnDefType.UNDEF));
    }

    @Test
    void sunSpecPowerUsesTheSelectedWordsOfOneRead() {
        String expression = "BIN2JSON:short watts; short sf;  ∩  JS:|((v) => v.watts * 10 ** v.sf)(JSON.parse(input))";
        try (var chains = mockConstruction(ChannelTransformation.class, (chain, context) -> {
            assertEquals(List.of(expression), context.arguments());
            when(chain.apply("4650FFFF")).thenReturn(Optional.of("1800"));
            when(chain.apply("00010000")).thenReturn(Optional.of("invalid"));
        })) {
            RecordingHandler h = start(Map.of(),
                    untyped("power", "Number:Power", Map.of("address", "40088,40091", "dataType", "hex",
                            "readTransform", expression, "nanValue", "0x8000", "unit", "W")),
                    channel("other", "number", Map.of("address", 40089)));
            assertEquals("Number:Power", acceptedItemType(h, "power"));
            assertEquals(1, h.polls.size());
            Poll poll = h.polls.getFirst();
            assertEquals(40088, poll.request().getReference());
            assertEquals(4, poll.request().getDataLength());
            ChannelUID uid = new ChannelUID(THING_UID, "power");
            poll.callback().handle(registers(poll.request(), 18000, 0x8000, 0, 0xFFFF));
            verify(callback).stateUpdated(eq(uid), eq(QuantityType.valueOf("1800 W")));
            poll.callback().handle(registers(poll.request(), 18000, 1, 2, 0x8000));
            verify(callback).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
            poll.callback().handle(registers(poll.request(), 0x8000, 1, 2, 0));
            poll.callback().handle(registers(poll.request(), 18000, 1, 2));
            poll.callback().handle(registers(poll.request(), 1, 2, 3, 0));
            poll.callback().handle(registers(poll.request(), 2, 2, 3, 0));
            assertEquals(1, chains.constructed().size());
            ChannelTransformation chain = chains.constructed().getFirst();
            verify(chain).apply("4650FFFF");
            verify(chain).apply("00010000");
            verify(chain).apply("00020000");
            verifyNoMoreInteractions(chain);
        }
    }

    @Test
    void hexTransformReturnsTypedStatesAndRejectsInvalidOutput() {
        try (var chains = mockConstruction(ChannelTransformation.class, (chain, context) -> {
            when(chain.apply("0001")).thenReturn(Optional.of(" ON "));
            when(chain.apply("0002")).thenReturn(Optional.of("CLOSED"));
            when(chain.apply("0003")).thenReturn(Optional.of("12.5"));
            when(chain.apply("0004")).thenReturn(Optional.of("100"));
            when(chain.apply("0005")).thenReturn(Optional.of("-1"));
            when(chain.apply("0006")).thenReturn(Optional.of("101"));
        })) {
            RecordingHandler h = start(Map.of(), transformedHex("alarm", "switch", 1),
                    transformedHex("door", "contact", 2), transformedHex("light", "dimmer", 3),
                    transformedHex("blind", "rollershutter", 4));
            assertEquals(4, chains.constructed().size());
            Poll poll = h.polls.getFirst();
            poll.callback().handle(registers(poll.request(), 1, 2, 3, 4));
            verify(callback).stateUpdated(new ChannelUID(THING_UID, "alarm"), OnOffType.ON);
            verify(callback).stateUpdated(new ChannelUID(THING_UID, "door"), OpenClosedType.CLOSED);
            verify(callback).stateUpdated(new ChannelUID(THING_UID, "light"), new PercentType(new BigDecimal("12.5")));
            verify(callback).stateUpdated(new ChannelUID(THING_UID, "blind"), new PercentType(100));

            // Swapped binary states and percentages outside 0..100 are invalid.
            poll.callback().handle(registers(poll.request(), 2, 1, 5, 6));
            for (String id : List.of("alarm", "door", "light", "blind")) {
                verify(callback).stateUpdated(new ChannelUID(THING_UID, id), UnDefType.UNDEF);
            }
        }
    }

    private static Channel transformedHex(String id, String type, int address) {
        return channel(id, type,
                Map.of("address", address, "dataType", "hex", "count", 1, "readTransform", "JS:|input"));
    }

    @Test
    void typedHexNeedsATransformationAndRemainsReadOnly() {
        RecordingHandler h = start(Map.of(),
                channel("alarm", "switch", Map.of("address", 1, "dataType", "hex", "count", 1)),
                channel("door", "contact", Map.of("address", 2, "dataType", "hex", "count", 1)),
                channel("light", "dimmer", Map.of("address", 3, "dataType", "hex", "count", 1)),
                channel("blind", "rollershutter", Map.of("address", 4, "dataType", "hex", "count", 1)),
                channel("writer", "switch", Map.of("address", 5, "dataType", "hex", "count", 1, "readTransform",
                        "JS:|input", "write", "always")));
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, h.getThing().getStatusInfo().getStatusDetail());
        assertTrue(h.polls.isEmpty());
    }

    @Test
    void hexSelectionKeepsDeclaredOrderAndUsesOneBasedAddresses() {
        RecordingHandler h = start(Map.of("addressing", 1),
                channel("record", "string", Map.of("address", "13, 11", "dataType", "hex")));
        Poll poll = h.polls.getFirst();
        assertEquals(10, poll.request().getReference());
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 1, 42, 0xABCD));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "record")), eq(new StringType("ABCD0001")));
    }

    private static Channel sparseRecord() {
        return channel("record", "string",
                Map.of("address", "0,1,2,3,4,90", "inputType", "input", "dataType", "hex", "skipGaps", true));
    }

    @Test
    void skipsUnselectedRegistersAndDiscardsIncompleteSamples() {
        RecordingHandler h = start(Map.of("maxGap", 100, "maxTries", 2), sparseRecord());
        ChannelUID uid = new ChannelUID(THING_UID, "record");
        Poll first = h.polls.getFirst();
        assertEquals(1, h.polls.size());
        assertEquals(0, first.request().getReference());
        assertEquals(5, first.request().getDataLength());
        first.callback().handle(registers(first.request(), 100, 200, 50, 215, 180));
        verify(callback, never()).stateUpdated(eq(uid), any());
        Poll status = h.oneTimePolls.getFirst();
        assertEquals(ModbusReadFunctionCode.READ_INPUT_REGISTERS, first.request().getFunctionCode());
        assertEquals(ModbusReadFunctionCode.READ_INPUT_REGISTERS, status.request().getFunctionCode());
        assertEquals(2, first.request().getMaxTries());
        assertEquals(2, status.request().getMaxTries());
        assertEquals(90, status.request().getReference());
        assertEquals(1, status.request().getDataLength());
        status.callback().handle(registers(status.request(), 10));
        verify(callback).stateUpdated(eq(uid), eq(new StringType("006400C8003200D700B4000A")));

        first.callback().handle(registers(first.request(), 1, 2, 3, 4, 5));
        fail(h.oneTimePolls.getLast(), new ModbusSlaveIOException());
        verify(callback).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
        first.callback().handle(registers(first.request(), 6, 7, 8, 9, 10));
        Poll retry = h.oneTimePolls.getLast();
        retry.callback().handle(registers(retry.request(), 0));
        verify(callback).stateUpdated(eq(uid), eq(new StringType("0006000700080009000A0000")));
        first.callback().handle(registers(first.request(), 6, 7));
        assertEquals(3, h.oneTimePolls.size());
        verify(callback, times(2)).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
    }

    @Test
    void failedOrSupersededSamplesCannotOverwriteLastCompleteRecord() {
        RecordingHandler h = start(Map.of("errorPolicy", "keepLast"), sparseRecord());
        ChannelUID uid = new ChannelUID(THING_UID, "record");
        Poll first = h.polls.getFirst();
        first.callback().handle(registers(first.request(), 6, 7, 8, 9, 10));
        Poll late = h.oneTimePolls.getLast();
        first.callback().handle(registers(first.request(), 6, 7, 8, 9, 10));
        Poll current = h.oneTimePolls.getLast();
        late.callback().handle(registers(late.request(), 1));
        verify(callback, never()).stateUpdated(eq(uid), any());
        current.callback().handle(registers(current.request(), 0));
        late.callback().handle(registers(late.request(), 1));
        first.callback().handle(registers(first.request(), 1, 2, 3, 4, 5));
        fail(h.oneTimePolls.getLast(), new ModbusSlaveIOException());
        fail(first, new ModbusSlaveIOException());
        assertEquals(3, h.oneTimePolls.size());
        verify(callback).stateUpdated(eq(uid), eq(new StringType("0006000700080009000A0000")));
        verify(callback, times(1)).stateUpdated(eq(uid), any());
    }

    @Test
    void sparseRefreshNeverReadsThroughAGapOrReusesFailedWords() {
        RecordingHandler h = start(Map.of(), sparseRecord());
        ChannelUID uid = new ChannelUID(THING_UID, "record");
        h.handleCommand(uid, RefreshType.REFRESH);
        Poll first = h.oneTimePolls.getFirst();
        assertEquals(5, first.request().getDataLength());
        first.callback().handle(registers(first.request(), 1, 2, 3, 4, 5));
        Poll status = h.oneTimePolls.getLast();
        assertEquals(90, status.request().getReference());
        assertEquals(1, status.request().getDataLength());
        fail(status, new ModbusSlaveIOException());
        verify(callback).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
        h.handleCommand(uid, RefreshType.REFRESH);
        Poll retry = h.oneTimePolls.getLast();
        assertEquals(0, retry.request().getReference());
        assertEquals(5, retry.request().getDataLength());
        retry.callback().handle(registers(retry.request(), 6, 7, 8, 9, 10));
        Poll last = h.oneTimePolls.getLast();
        last.callback().handle(registers(last.request(), 1));
        verify(callback).stateUpdated(eq(uid), eq(new StringType("0006000700080009000A0001")));
    }

    @Test
    void sparseRunsHonourBlockLimitAndRemainIsolatedFromOtherChannels() {
        RecordingHandler h = start(Map.of("maxBlockRegisters", 2, "maxGap", 100), sparseRecord(),
                channel("other", "number", Map.of("inputType", "input", "address", 6)));
        assertEquals(2, h.polls.size());
        Poll first = h.polls.stream().filter(p -> p.request().getReference() == 0).findFirst().orElseThrow();
        assertEquals(2, first.request().getDataLength());
        first.callback().handle(registers(first.request(), 10, 11));
        Poll second = h.oneTimePolls.getLast();
        assertEquals(2, second.request().getReference());
        assertEquals(2, second.request().getDataLength());
        second.callback().handle(registers(second.request(), 12, 13));
        Poll third = h.oneTimePolls.getLast();
        assertEquals(4, third.request().getReference());
        assertEquals(1, third.request().getDataLength());
        third.callback().handle(registers(third.request(), 14));
        Poll last = h.oneTimePolls.getLast();
        assertEquals(90, last.request().getReference());
        h.dispose();
        last.callback().handle(registers(last.request(), 0));
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, "record")), any());
    }

    @Test
    void readsHuaweiHousePowerAcrossThreeRanges() {
        String expression = "BIN2JSON:int inverter; ushort status; int grid;  ∩  JS:|((v) => "
                + "v.status === 1 && [v.inverter, v.grid].every(w => w > -0x80000000 && w < 0x7FFFFFFF) "
                + "? v.inverter - v.grid : \"UNDEF\")(JSON.parse(input))";
        try (var chains = mockConstruction(ChannelTransformation.class, (chain, context) -> {
            assertEquals(List.of(expression), context.arguments());
            when(chain.apply("00000DAC0001000004B0")).thenReturn(Optional.of("2300"));
            when(chain.apply("00000DAC0000000004B0")).thenReturn(Optional.of("UNDEF"));
        })) {
            RecordingHandler h = start(Map.of(),
                    untyped("house-power", "Number:Power",
                            Map.of("inputType", "holding", "address", "32080,32081,37100,37113,37114", "skipGaps", true,
                                    "dataType", "hex", "swap", "none", "readTransform", expression, "unit", "W")));
            assertEquals(1, h.polls.size());
            Poll inverter = h.polls.getFirst();
            assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, inverter.request().getFunctionCode());
            assertEquals(32080, inverter.request().getReference());
            assertEquals(2, inverter.request().getDataLength());
            ChannelUID uid = new ChannelUID(THING_UID, "house-power");
            for (int status : List.of(1, 0)) {
                inverter.callback().handle(registers(inverter.request(), 0, 3500));
                Poll meter = h.oneTimePolls.getLast();
                assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, meter.request().getFunctionCode());
                assertEquals(37100, meter.request().getReference());
                assertEquals(1, meter.request().getDataLength());
                meter.callback().handle(registers(meter.request(), status));
                Poll grid = h.oneTimePolls.getLast();
                assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, grid.request().getFunctionCode());
                assertEquals(37113, grid.request().getReference());
                assertEquals(2, grid.request().getDataLength());
                grid.callback().handle(registers(grid.request(), 0, 1200));
            }
            assertEquals(4, h.oneTimePolls.size());
            assertEquals(1, chains.constructed().size());
            verify(callback).stateUpdated(eq(uid), eq(QuantityType.valueOf("2300 W")));
            verify(callback).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
        }
    }

    @Test
    void sparseRefreshUsesOnlyRequestedRunsAndRestoresDeclarationOrder() {
        RecordingHandler h = start(Map.of("addressing", 1), channel("record", "string",
                Map.of("address", "301,2,3,19", "dataType", "hex", "skipGaps", true, "scanInterval", 0)));
        assertTrue(h.polls.isEmpty());
        Poll first = h.oneTimePolls.getFirst();
        assertEquals(1, first.request().getReference());
        assertEquals(2, first.request().getDataLength());
        first.callback().handle(registers(first.request(), 1, 2));
        Poll second = h.oneTimePolls.get(1);
        assertEquals(18, second.request().getReference());
        assertEquals(1, second.request().getDataLength());
        second.callback().handle(registers(second.request(), 3));
        Poll third = h.oneTimePolls.get(2);
        assertEquals(300, third.request().getReference());
        assertEquals(1, third.request().getDataLength());
        third.callback().handle(registers(third.request(), 4));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "record")), eq(new StringType("0004000100020003")));
    }

    @ParameterizedTest
    @CsvSource({ "none,      false, 0x11223344", "byte,      false, 0x22114433", "word,      false, 0x33441122",
            "word_byte, false, 0x44332211", "none,      true,  0x11223344", "byte,      true,  0x22114433",
            "word,      true,  0x33441122", "word_byte, true,  0x44332211" })
    void selectedInt32AppliesSwapAfterRestoringListOrder(String swap, boolean skipGaps, int expected) {
        RecordingHandler h = start(Map.of(), channel("value", "number",
                Map.of("address", "105,100", "dataType", "int32", "swap", swap, "skipGaps", skipGaps)));
        ChannelUID uid = new ChannelUID(THING_UID, "value");
        Poll first = h.polls.getFirst();
        assertEquals(100, first.request().getReference());
        if (skipGaps) {
            assertEquals(1, first.request().getDataLength());
            first.callback().handle(registers(first.request(), 0x3344));
            verify(callback, never()).stateUpdated(eq(uid), any());
            Poll second = h.oneTimePolls.getFirst();
            assertEquals(105, second.request().getReference());
            assertEquals(1, second.request().getDataLength());
            second.callback().handle(registers(second.request(), 0x1122));
        } else {
            assertEquals(6, first.request().getDataLength());
            first.callback().handle(registers(first.request(), 0x3344, 1, 2, 3, 4, 0x1122));
            assertTrue(h.oneTimePolls.isEmpty());
        }
        verify(callback).stateUpdated(eq(uid), eq(new DecimalType(expected)));
    }

    @Test
    void selectedInt32UsesListOrderAndChecksTheAssembledValue() {
        RecordingHandler h = start(Map.of(), channel("value", "number",
                Map.of("address", "105,100", "dataType", "int32", "skipGaps", false, "nanValue", "0x00010002")));
        Poll poll = h.polls.getFirst();
        assertEquals(100, poll.request().getReference());
        assertEquals(6, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 2, 0, 0, 0, 0, 0xFFFF));
        ChannelUID uid = new ChannelUID(THING_UID, "value");
        verify(callback).stateUpdated(eq(uid), eq(new DecimalType(-65534)));
        poll.callback().handle(registers(poll.request(), 2, 0, 0, 0, 0, 1));
        verify(callback).stateUpdated(eq(uid), eq(UnDefType.UNDEF));
    }

    @Test
    void selectedFloat64UsesListOrderAcrossRequests() {
        RecordingHandler h = start(Map.of(),
                channel("value", "number", Map.of("address", "301,2,300,3", "dataType", "float64", "skipGaps", true)));
        Poll first = h.polls.getFirst();
        assertEquals(2, first.request().getReference());
        first.callback().handle(registers(first.request(), 0, 0));
        Poll second = h.oneTimePolls.getFirst();
        assertEquals(300, second.request().getReference());
        second.callback().handle(registers(second.request(), 0, 0x3FF8));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "value")), eq(new DecimalType("1.5")));
    }

    @Test
    void selectedStringUsesListOrderWithoutCount() {
        RecordingHandler h = start(Map.of(), channel("text", "string", Map.of("address", "3,1", "dataType", "string")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x4344, 0, 0x4142));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "text")), eq(new StringType("ABCD")));
    }

    @Test
    void rejectsAddressListsWithWrongWidthsOrWrites() {
        RecordingHandler h = start(Map.of(),
                channel("wide", "number", Map.of("address", "0,1,2", "dataType", "uint32")),
                channel("short", "number", Map.of("address", "0,1", "dataType", "int64")),
                channel("bits", "number", Map.of("address", "0,1", "dataType", "int32", "inputType", "coil")),
                channel("writer", "number", Map.of("address", "0,2", "dataType", "int32", "write", "always")));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wide: uint32 requires exactly 2 addresses"));
        assertTrue(description.contains("short: int64 requires exactly 4 addresses"));
        assertTrue(description.contains("bits: address lists require holding or input registers"));
        assertTrue(description.contains("writer: address lists are read-only; set write to never"));
        assertTrue(h.polls.isEmpty());
    }

    @Test
    void invalidSelectionsAreNeverPolled() {
        RecordingHandler h = start(Map.of(), channel("gap", "string", Map.of("address", "0,125", "dataType", "hex")),
                channel("empty", "string", Map.of("address", "0,", "dataType", "hex")),
                channel("count", "string", Map.of("address", "0,1", "dataType", "hex", "count", 2)),
                channel("scalar", "number", Map.of("address", "0,1")),
                channel("outside", "string", Map.of("address", "0,65536", "dataType", "hex")),
                channel("transform", "number", Map.of("address", 0, "readTransform", "JS:|input")));
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, h.getThing().getStatusInfo().getStatusDetail());
        assertTrue(h.polls.isEmpty());
    }

    @Test
    void hexRejectsInvalidSpansTablesAndWriters() {
        RecordingHandler h = start(Map.of(), channel("missing", "string", Map.of("address", 0, "dataType", "hex")),
                channel("tooLong", "string", Map.of("address", 0, "dataType", "hex", "count", 126)),
                channel("end", "string", Map.of("address", 65535, "dataType", "hex", "count", 2)),
                channel("coil", "string", Map.of("address", 0, "inputType", "coil", "dataType", "hex", "count", 1)),
                channel("wrong", "number", Map.of("address", 0, "dataType", "hex", "count", 1)),
                channel("writer", "string", Map.of("address", 0, "write", "only", "dataType", "hex", "count", 1)));
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, h.getThing().getStatusInfo().getStatusDetail());
        assertTrue(h.polls.isEmpty());
        command(h, "writer", "1");
        assertTrue(h.writes.isEmpty());
    }

    @Test
    void shortResponseDoesNotInventMissingRegisters() {
        RecordingHandler h = start(Map.of(), channel("single", "number", Map.of("address", 10)),
                channel("pair", "number", Map.of("address", 11, "dataType", "uint32")));
        Poll poll = h.polls.getFirst();
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 7, 42));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "single")), eq(new DecimalType(7)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "pair")), eq(UnDefType.UNDEF));
    }

    @Test
    void nanValueIsComparedWithTheOwnBits() {
        RecordingHandler h = start(Map.of(),
                channel("low", "number", Map.of("address", 1, "dataType", "int8", "nanValue", "-128")),
                channel("mode", "number", Map.of("address", 1, "bit", 12, "bitLength", 4, "nanValue", "15")),
                channel("whole", "number", Map.of("address", 1, "dataType", "uint16", "nanValue", "0x80")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0xF180));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "low")), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "whole")), eq(new DecimalType(0xF180)));
    }

    @Test
    void nanValueWiderThanTheBitsIsComparedWithTheRegister() {
        RecordingHandler h = start(Map.of(),
                channel("stage1", "contact", Map.of("address", 1, "bit", 12, "nanValue", "0x8000")),
                channel("stage2", "contact", Map.of("address", 2, "bit", 12, "nanValue", "0x8000")),
                channel("top", "contact", Map.of("address", 3, "bit", 15, "nanValue", "0x8000")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x8000, 0x9000, 0x8000));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "stage1")), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "stage2")), eq(OpenClosedType.OPEN));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "top")), eq(UnDefType.UNDEF));
    }

    @Test
    void nanValueTakesSeveralValues() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "nanValue", "0x8000, 0x9000")),
                channel("b", "number", Map.of("address", 2, "nanValue", "0x8000, 0x9000")),
                channel("c", "number", Map.of("address", 3, "nanValue", "0x8000, 0x9000")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x8000, 0x9000, 215));

        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "b")), eq(UnDefType.UNDEF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "c")), eq(new DecimalType(215)));
    }

    @Test
    void waitsForTheBridge() {
        Bridge bridge = mock(Bridge.class);
        when(bridge.getStatus()).thenReturn(ThingStatus.OFFLINE);
        ThingUID bridgeUID = new ThingUID("modbus:tcp:bridge");
        when(callback.getBridge(bridgeUID)).thenReturn(bridge);
        Thing thing = ThingBuilder.create(GenericBindingConstants.THING_TYPE_GENERIC, THING_UID).withBridge(bridgeUID)
                .withChannels(channel("a", "number", Map.of("address", 1))).build();
        RecordingHandler h = start(thing);

        assertEquals(ThingStatusDetail.BRIDGE_OFFLINE, h.getThing().getStatusInfo().getStatusDetail());
        assertTrue(h.polls.isEmpty());
    }

    @Test
    void invalidChannelDoesNotTakeAThingWithoutLinksOffline() {
        when(callback.isChannelLinked(any())).thenReturn(false);
        RecordingHandler h = new RecordingHandler(
                thing(Map.of(), channel("good", "number", Map.of("address", 1)), channel("bad", "number", Map.of())));
        handler = h;
        connect(h);
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertTrue(String.valueOf(h.getThing().getStatusInfo().getDescription()).contains("bad: address missing"));
    }

    @Test
    void itemTypesAreAppliedOnce() {
        RecordingHandler h = start(Map.of(),
                untyped("power", "Number:Power", Map.of("address", 1, "unit", "W", "nanValue", 32768)));
        assertEquals("modbus:number", channelType(h, "power"));
        List<Channel> channels = h.getThing().getChannels();
        h.dispose();
        h.modbusInitialize();
        assertSame(channels.getFirst(), h.getThing().getChannels().getFirst());
    }

    @Test
    void ownValuesForOnAndOff() {
        RecordingHandler h = start(Map.of(),
                channel("order", "switch",
                        Map.of("address", 1, "commandOn", 2, "commandOff", 1, "scanInterval", 0, "write", "always")),
                channel("mode", "switch", Map.of("address", 2, "commandOn", 5, "write", "always")),
                channel("inverted", "contact", Map.of("address", 3, "bit", 0, "stateOn", 0)),
                channel("offOnly", "switch", Map.of("address", 4, "commandOff", 2)));
        command(h, "order", "ON");
        h.writes.getLast().succeed();
        command(h, "order", "OFF");
        h.writes.getLast().succeed();
        command(h, "mode", "ON");
        h.writes.getLast().succeed();
        command(h, "mode", "OFF");
        assertEquals(List.of(2, 1, 5, 0), h.writes.stream().map(w -> w.register(0)).toList());

        Poll poll = h.polls.getFirst();
        assertEquals(2, poll.request().getReference());
        poll.callback().handle(registers(poll.request(), 4, 0, 2));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(OnOffType.OFF));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "inverted")), eq(OpenClosedType.OPEN));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "offOnly")), eq(OnOffType.OFF));
        poll.callback().handle(registers(poll.request(), 5, 1, 1));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "mode")), eq(OnOffType.ON));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "inverted")), eq(OpenClosedType.CLOSED));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "offOnly")), eq(OnOffType.ON));
    }

    @Test
    void dimmerAndRollershutterArePercentages() {
        RecordingHandler h = start(Map.of(),
                channel("dimmer", "dimmer",
                        Map.of("address", 1, "dataType", "uint8", "scale", new BigDecimal("0.5"), "write", "always")),
                channel("shutter", "rollershutter", Map.of("address", 2, "write", "always")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 150, 101));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "dimmer")), eq(new PercentType(75)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "shutter")), eq(UnDefType.UNDEF));

        command(h, "shutter", "DOWN");
        assertEquals(100, h.writes.getLast().register(0));
        h.writes.getLast().succeed();
        command(h, "shutter", "UP");
        assertEquals(0, h.writes.getLast().register(0));
        h.writes.getLast().succeed();
        command(h, "dimmer", "ON");
        answerRead(h, 0, 0);
        assertEquals(200, h.writes.getLast().register(0));
    }

    private static Channel timestamp(String id, String channel, String event) {
        return ChannelBuilder.create(new ChannelUID(THING_UID, id), "DateTime")
                .withType(new ChannelTypeUID("modbus", "timestamp"))
                .withConfiguration(new Configuration(Map.of("channel", channel, "event", event))).build();
    }

    private void verifyStamped(String id, int times) {
        verify(callback, times(times)).stateUpdated(eq(new ChannelUID(THING_UID, id)), any(DateTimeType.class));
    }

    @Test
    void timestampsShowWhatHappenedToAChannel() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "write", "always")),
                channel("b", "number", Map.of("address", 50, "write", "always")),
                timestamp("a-read", "a", "read-success"), timestamp("a-read-error", "a", "read-error"),
                timestamp("a-write", "a", "write-success"), timestamp("a-write-error", "a", "write-error"),
                timestamp("wrong", "c", "read-error"));
        Poll a = h.polls.stream().filter(p -> p.request().getReference() == 1).findFirst().orElseThrow();
        Poll b = h.polls.stream().filter(p -> p.request().getReference() == 50).findFirst().orElseThrow();
        b.callback().handle(registers(b.request(), 1));
        fail(b, new ModbusSlaveIOException());
        verifyStamped("a-read", 0);
        verifyStamped("a-read-error", 0);

        a.callback().handle(registers(a.request(), 1));
        a.callback().handle(registers(a.request(), 1));
        verifyStamped("a-read", 2);
        fail(a, new ModbusSlaveIOException());
        verifyStamped("a-read-error", 1);

        command(h, "a", "7");
        h.writes.getLast().succeed();
        verifyStamped("a-write", 1);
        command(h, "a", "8");
        Write write = h.writes.getLast();
        write.failure().handle(new AsyncModbusFailure<>(write.request(), new ModbusSlaveIOException()));
        verifyStamped("a-write", 1);
        verifyStamped("a-write-error", 1);
        command(h, "a", "70000");
        verifyStamped("a-write-error", 2);

        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wrong: no channel c"), description);
    }

    @Test
    void readTimestampPollsAChannelThatIsNotLinked() {
        when(callback.isChannelLinked(any())).thenReturn(false);
        when(callback.isChannelLinked(new ChannelUID(THING_UID, "a-read"))).thenReturn(true);
        RecordingHandler h = new RecordingHandler(thing(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 50)), timestamp("a-read", "a", "read-success")));
        handler = h;
        connect(h);
        assertEquals(List.of(1), h.polls.stream().map(p -> p.request().getReference()).toList());
    }

    @Test
    void writeWithoutConnectionCountsAsWriteError() {
        Thing thing = thing(Map.of(), channel("a", "number", Map.of("address", 1, "write", "always")),
                timestamp("a-write-error", "a", "write-error"));
        RecordingHandler h = new RecordingHandler(thing) {
            @Override
            public Future<?> submitOneTimeWrite(ModbusWriteRequestBlueprint request, ModbusWriteCallback resultCallback,
                    ModbusFailureCallback<ModbusWriteRequestBlueprint> failureCallback) {
                throw new IllegalStateException("no connection");
            }
        };
        handler = h;
        when(callback.isChannelLinked(any())).thenReturn(true);
        connect(h);
        command(h, "a", "1");
        command(h, "a", "2");
        verifyStamped("a-write-error", 2);
    }

    @Test
    void pollIntervals() {
        RecordingHandler h = start(Map.of("scanInterval", 0),
                channel("fast", "number", Map.of("address", 1, "scanInterval", new BigDecimal("0.5"))),
                channel("onRequest", "number", Map.of("address", 2)),
                channel("wrong", "number", Map.of("address", 3, "scanInterval", new BigDecimal("0.001"))));
        assertEquals(1, h.polls.size());
        assertEquals(1, h.polls.getFirst().request().getDataLength());
        assertEquals("block1=holding 1+1 @0.5s [fast]",
                h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_BLOCKS));

        // the first value, then one for every request
        assertEquals(1, h.oneTimePolls.size());
        h.handleCommand(new ChannelUID(THING_UID, "onRequest"), RefreshType.REFRESH);
        assertEquals(List.of(2, 2), h.oneTimePolls.stream().map(p -> p.request().getReference()).toList());
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("wrong: scanInterval must be 0 or at least 0.01"), description);
    }

    @Test
    void separateNamedBlocksKeepReadsOffACommandRegister() {
        RecordingHandler h = start(Map.of("maxGap", 1),
                channel("speed", "number", Map.of("address", 10, "block", "motor")),
                channel("demand", "number", Map.of("address", 11, "write", "only", "min", 0, "max", 100)),
                channel("load", "number", Map.of("address", 12, "block", "drive")));

        assertEquals(2, h.polls.size());
        assertEquals(1, pollAt(h, 10).request().getDataLength());
        assertEquals(1, pollAt(h, 12).request().getDataLength());
        h.handleCommand(new ChannelUID(THING_UID, "demand"), RefreshType.REFRESH);
        command(h, "demand", "60");
        assertTrue(h.oneTimePolls.isEmpty());
        Write write = h.writes.getFirst();
        assertEquals(ModbusWriteFunctionCode.WRITE_SINGLE_REGISTER, write.request().getFunctionCode());
        assertEquals(11, write.address());
        assertEquals(60, write.register(0));
    }

    @Test
    void namedBlockIncludesGapsEvenWhenAutomaticGroupingIsOff() {
        RecordingHandler h = start(Map.of("blocks", "off", "maxGap", 0, "maxBlockRegisters", 2),
                channel("speed", "number", Map.of("address", 10, "block", "motor")),
                channel("demand", "number", Map.of("address", 11, "write", "only")),
                channel("load", "number", Map.of("address", 12, "block", "motor")));

        assertEquals(1, h.polls.size());
        Poll poll = pollAt(h, 10);
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 50, 60, 70));
        verifyPosted("speed", 50, 1);
        verifyPosted("load", 70, 1);
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, "demand")), any());
    }

    @Test
    void convertsUnitsBeforeLimitsAndInverseScaling() {
        RecordingHandler h = start(Map.of(),
                untyped("power", "Number:Power", Map.of("address", 12, "unit", "W", "write", "always", "scale",
                        new BigDecimal("0.1"), "offset", new BigDecimal("10"), "max", 1100, "dataType", "uint16")));
        ChannelUID uid = new ChannelUID(THING_UID, "power");
        h.handleCommand(uid, QuantityType.valueOf("1 kW"));
        assertEquals(9900, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();
        h.handleCommand(uid, QuantityType.valueOf("1.2 kW"));
        h.handleCommand(uid, QuantityType.valueOf("1 kWh"));
        assertEquals(1, h.writes.size());
        Poll read = h.polls.getFirst();
        read.callback().handle(registers(read.request(), 9900));
        verify(callback).stateUpdated(eq(uid), eq(QuantityType.valueOf("1000 W")));
    }

    @Test
    void distinguishesDimensionlessQuantitiesFromPercentageControls() {
        RecordingHandler h = start(Map.of(), untyped("soc", "Number:Dimensionless", Map.of("address", 10, "unit", "%")),
                untyped("light", "Dimmer", Map.of("address", 11, "write", "always")),
                untyped("blind", "Rollershutter", Map.of("address", 12, "write", "always")));
        assertEquals("Number:Dimensionless", acceptedItemType(h, "soc"));
        assertEquals("modbus:number", channelType(h, "soc"));
        assertEquals("modbus:dimmer", channelType(h, "light"));
        assertEquals("modbus:rollershutter", channelType(h, "blind"));
        Poll read = h.polls.getFirst();
        read.callback().handle(registers(read.request(), 50, 50, 50));
        var state = org.mockito.ArgumentCaptor.forClass(State.class);
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "soc")), state.capture());
        assertTrue(state.getValue() instanceof QuantityType<?>);
        assertEquals(QuantityType.valueOf("50 %"), state.getValue());
        for (String id : List.of("light", "blind")) {
            verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, id)), state.capture());
            assertTrue(state.getValue() instanceof PercentType);
            assertEquals(new PercentType(50), state.getValue());
        }
    }

    @Test
    void commandAddressSelectsTheWritableTableForTheReadFamily() {
        RecordingHandler h = start(Map.of(),
                channel("input", "switch",
                        Map.of("inputType", "input", "address", 1, "bit", 2, "commandAddress", 11, "write", "always")),
                channel("discrete", "switch",
                        Map.of("inputType", "discrete_input", "address", 2, "commandAddress", 12, "write", "always")));
        command(h, "input", "ON");
        Write register = h.writes.getFirst();
        assertInstanceOf(ModbusWriteRegisterRequestBlueprint.class, register.request());
        assertEquals(11, register.address());
        assertEquals(1, register.register(0));
        register.succeed();
        command(h, "discrete", "ON");
        Write coil = h.writes.getLast();
        assertInstanceOf(ModbusWriteCoilRequestBlueprint.class, coil.request());
        assertEquals(12, coil.address());
        assertTrue(h.oneTimePolls.isEmpty());
    }

    @Test
    void resolvedChannelTypesSurviveHandlerRecreation() {
        RecordingHandler initial = start(Map.of(), untyped("power", "Number:Power", Map.of("address", 1, "unit", "W")),
                untyped("lamp", "Dimmer", Map.of("address", 2)),
                untyped("blind", "Rollershutter", Map.of("address", 3)),
                untyped("door", "Contact", Map.of("address", 4, "inputType", "discrete_input")),
                untyped("status", "String", Map.of("address", 5)), untyped("pump", "Switch", Map.of("address", 6)));
        Thing resolved = initial.getThing();
        initial.dispose();
        RecordingHandler restored = start(resolved);
        assertEquals("Number:Power", acceptedItemType(restored, "power"));
        assertEquals("modbus:number", channelType(restored, "power"));
        for (var entry : Map
                .of("lamp", "Dimmer", "blind", "Rollershutter", "door", "Contact", "status", "String", "pump", "Switch")
                .entrySet()) {
            assertEquals(entry.getValue(), acceptedItemType(restored, entry.getKey()));
            assertEquals("modbus:" + entry.getValue().toLowerCase(Locale.ROOT), channelType(restored, entry.getKey()));
        }
    }

    @Test
    void thingWithWriteOnlyChannelsIsOnline() {
        RecordingHandler h = start(Map.of(), channel("a", "switch",
                Map.of("address", 1, "commandOn", 2, "commandOff", 1, "write", "only", "verify", true)));
        assertTrue(h.polls.isEmpty());
        h.handleCommand(new ChannelUID(THING_UID, "a"), RefreshType.REFRESH);
        assertTrue(h.oneTimePolls.isEmpty());
        command(h, "a", "ON");
        assertEquals(2, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertNull(h.getThing().getStatusInfo().getDescription());
    }

    @Test
    void readsOnRequestKeepTimestampsAndErrors() {
        RecordingHandler h = start(Map.of("scanInterval", 0), channel("a", "number", Map.of("address", 1)),
                timestamp("a-read", "a", "read-success"), timestamp("a-read-error", "a", "read-error"));
        answerRead(h, 0, 5);
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(new DecimalType(5)));
        verifyStamped("a-read", 1);

        h.handleCommand(new ChannelUID(THING_UID, "a"), RefreshType.REFRESH);
        fail(h.oneTimePolls.get(1), new ModbusSlaveIOException());
        verifyStamped("a-read-error", 1);
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(UnDefType.UNDEF));
    }

    @Test
    void invertedCoil() {
        RecordingHandler h = start(Map.of(), channel("coil", "switch",
                Map.of("address", 3, "inputType", "coil", "commandOn", 0, "commandOff", 1, "write", "always")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(new AsyncModbusReadResult(poll.request(), new BitArray(false)));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "coil")), eq(OnOffType.ON));
        command(h, "coil", "OFF");
        assertTrue(((ModbusWriteCoilRequestBlueprint) h.writes.getFirst().request()).getCoils().getBit(0));
    }

    @Test
    void repeatsUnchangedValues() {
        RecordingHandler h = start(Map.of("updateUnchangedInterval", 0), channel("a", "number", Map.of("address", 1)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        poll.callback().handle(registers(poll.request(), 1));
        verify(callback, times(2)).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(new DecimalType(1)));
        h.dispose();

        h = start(Map.of(), channel("b", "number", Map.of("address", 1)));
        poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        poll.callback().handle(registers(poll.request(), 1));
        verifyPosted("b", 1, 1);
        h.lastStateTime.put("b", System.currentTimeMillis() - 1000);
        poll.callback().handle(registers(poll.request(), 1));
        verifyPosted("b", 1, 2);
    }

    @Test
    void channelsInOneBlockOverrideTheRepeatIntervalIndependently() {
        RecordingHandler h = start(Map.of("updateUnchangedInterval", 0),
                channel("every", "number", Map.of("address", 1)),
                channel("limited", "number", Map.of("address", 2, "updateUnchangedInterval", new BigDecimal("30.5"))));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1, 2));
        poll.callback().handle(registers(poll.request(), 1, 2));
        verifyPosted("every", 1, 2);
        verifyPosted("limited", 2, 1);

        h.lastStateTime.put("limited", System.currentTimeMillis() - 31000);
        poll.callback().handle(registers(poll.request(), 1, 2));
        verifyPosted("limited", 2, 2);
        poll.callback().handle(registers(poll.request(), 1, 3));
        verifyPosted("limited", 3, 1);
    }

    @Test
    void failedBlockAppliesEachPolicyWhileOtherBlocksAnswer() {
        RecordingHandler h = start(Map.of("adaptive", false, "errorPolicy", "keepLast"),
                channel("held", "number", Map.of("address", 1)),
                channel("cleared", "number", Map.of("address", 2, "errorPolicy", "undef")),
                channel("other", "number", Map.of("address", 100)));
        Poll block = pollAt(h, 1);
        Poll other = pollAt(h, 100);
        block.callback().handle(registers(block.request(), 1, 2));
        for (int i = 0; i < 3; i++) {
            fail(block, new ModbusSlaveIOException());
            other.callback().handle(registers(other.request(), 3));
        }
        verify(callback, never()).stateUpdated(new ChannelUID(THING_UID, "held"), UnDefType.UNDEF);
        verify(callback).stateUpdated(new ChannelUID(THING_UID, "cleared"), UnDefType.UNDEF);
        block.callback().handle(registers(block.request(), 1, 2));
        verifyPosted("held", 1, 1);
        verifyPosted("cleared", 2, 2);
    }

    @Test
    void bridgeOutageRespectsChannelOverrides() {
        RecordingHandler h = start(Map.of(), channel("cleared", "number", Map.of("address", 1)),
                channel("held", "number", Map.of("address", 2, "errorPolicy", "keepLast")));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1, 2));
        ThingStatusInfo offline = mock(ThingStatusInfo.class);
        when(offline.getStatus()).thenReturn(ThingStatus.OFFLINE);
        h.bridgeStatusChanged(offline);
        verify(callback).stateUpdated(new ChannelUID(THING_UID, "cleared"), UnDefType.UNDEF);
        verify(callback, never()).stateUpdated(new ChannelUID(THING_UID, "held"), UnDefType.UNDEF);
    }

    @Test
    void onDemandReadFailureRespectsChannelOverride() {
        RecordingHandler h = start(Map.of("scanInterval", 0),
                channel("held", "number", Map.of("address", 1, "errorPolicy", "keepLast")));
        answerRead(h, 0, 5);
        h.handleCommand(new ChannelUID(THING_UID, "held"), RefreshType.REFRESH);
        fail(h.oneTimePolls.get(1), new ModbusSlaveIOException());
        verifyPosted("held", 5, 1);
        verify(callback, never()).stateUpdated(new ChannelUID(THING_UID, "held"), UnDefType.UNDEF);
    }

    @Test
    void invalidOverridesSkipOnlyTheAffectedChannels() {
        RecordingHandler h = start(Map.of(), channel("good", "number", Map.of("address", 1)),
                channel("badPolicy", "number", Map.of("address", 2, "errorPolicy", "ignore")),
                channel("badInterval", "number", Map.of("address", 3, "updateUnchangedInterval", -1)));
        assertEquals(1, h.polls.size());
        assertEquals(1, pollAt(h, 1).request().getDataLength());
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("errorPolicy"), description);
        assertTrue(description.contains("updateUnchangedInterval"), description);
    }

    private void verifyPosted(String id, int value, int times) {
        verify(callback, times(times)).stateUpdated(eq(new ChannelUID(THING_UID, id)), eq(new DecimalType(value)));
    }

    @Test
    void failedCommandPostsTheLastValueAgain() {
        RecordingHandler h = start(Map.of(),
                channel("mode", "number", Map.of("address", 1, "bit", 12, "bitLength", 2, "write", "always")),
                channel("value", "number", Map.of("address", 2, "write", "always")));
        command(h, "mode", "5");
        verify(callback, never()).stateUpdated(any(), any(State.class));

        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x2000, 7));
        command(h, "mode", "5");
        verifyPosted("mode", 2, 2);

        command(h, "mode", "3");
        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());
        verifyPosted("mode", 2, 3);

        command(h, "value", "9");
        Write write = h.writes.getFirst();
        verifyPosted("value", 7, 1);
        write.failure().handle(new AsyncModbusFailure<>(write.request(), new ModbusSlaveIOException()));
        verifyPosted("value", 7, 2);
    }

    @Test
    void firstPollAfterACommandPostsAnUnchangedValue() {
        RecordingHandler h = start(Map.of(), channel("value", "number", Map.of("address", 1, "write", "always")),
                channel("readOnly", "number", Map.of("address", 2)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 7, 8));
        command(h, "value", "9");
        h.writes.getFirst().succeed();
        command(h, "readOnly", "9");
        for (int i = 0; i < 2; i++) {
            poll.callback().handle(registers(poll.request(), 7, 8));
        }
        verifyPosted("value", 7, 2);
        verifyPosted("readOnly", 8, 2);
    }

    private static GenericActions actions(RecordingHandler h) {
        assertTrue(h.getServices().contains(GenericActions.class));
        GenericActions actions = new GenericActions();
        actions.setThingHandler(h);
        return actions;
    }

    @Test
    void rawActionsSelectFunctionByMethodAndUseProtocolAddresses() throws Exception {
        RecordingHandler h = start(
                Map.of("slave", 7, "addressing", 1, "swap", "byte", "writeMultiple", true, "writeMaxTries", 2));
        GenericActions actions = actions(h);

        var results = List.of(actions.writeCoil(0, true), actions.writeHoldingRegister(65535, 0xFE12),
                actions.writeCoils(2, new boolean[] { false }), actions.writeHoldingRegisters(3, new int[] { 0 }));
        for (int i = 0; i < 4; i++) {
            assertEquals(i + 1, h.writes.size());
            Write write = h.writes.get(i);
            assertEquals(7, write.request().getUnitID());
            assertEquals(2, write.request().getMaxTries());
            assertFalse(results.get(i).isDone());
            write.succeed();
            assertSame(write.request(), results.get(i).get(5, TimeUnit.SECONDS).getRequest());
        }
        assertEquals(List.of(0, 65535, 2, 3), h.writes.stream().map(Write::address).toList());
        assertEquals(
                List.of(ModbusWriteFunctionCode.WRITE_COIL, ModbusWriteFunctionCode.WRITE_SINGLE_REGISTER,
                        ModbusWriteFunctionCode.WRITE_MULTIPLE_COILS, ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS),
                h.writes.stream().map(w -> w.request().getFunctionCode()).toList());
        assertEquals(0xFE12, h.writes.get(1).register(0));
        assertEquals(0, h.writes.get(3).register(0));
        assertTrue(((ModbusWriteCoilRequestBlueprint) h.writes.getFirst().request()).getCoils().getBit(0));
        assertFalse(((ModbusWriteCoilRequestBlueprint) h.writes.get(2).request()).getCoils().getBit(0));
        assertTrue(h.oneTimePolls.isEmpty());
    }

    @Test
    void rawWritesKeepPayloadAndWaitForReadModifyWrite() {
        RecordingHandler h = start(Map.of(),
                channel("bit", "switch", Map.of("address", 10, "bit", 0, "write", "always")));
        GenericActions actions = actions(h);
        command(h, "bit", "ON");
        int[] words = { 0xFFFF, 42 };
        boolean[] bits = { true, false };
        var failed = actions.writeHoldingRegisters(10, words);
        assertFalse(actions.writeCoils(4, bits).isDone());
        words[0] = 0;
        bits[0] = false;
        command(h, "bit", "OFF");

        assertTrue(h.writes.isEmpty());
        answerRead(h, 0, 2);
        assertEquals(3, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();
        Write registers = h.writes.get(1);
        assertEquals(0xFFFF, registers.register(0));
        assertEquals(42, registers.register(1));
        registers.failure().handle(new AsyncModbusFailure<>(registers.request(), new ModbusSlaveIOException()));
        assertInstanceOf(ModbusSlaveIOException.class, failureOf(failed));
        Write coils = h.writes.get(2);
        BitArray written = ((ModbusWriteCoilRequestBlueprint) coils.request()).getCoils();
        assertTrue(written.getBit(0));
        assertFalse(written.getBit(1));
        assertEquals(1, h.oneTimePolls.size());
        coils.succeed();
        assertEquals(2, h.oneTimePolls.size());
    }

    private static Throwable failureOf(CompletableFuture<?> result) {
        return Objects.requireNonNull(
                assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS)).getCause());
    }

    @Test
    void rawWriteExceptionStopsDependentWriteAndPreservesDeviceCode() throws Exception {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        var sequence = actions.writeHoldingRegister(10, 42).thenCompose(r -> actions.writeCoil(11, true));
        var independent = actions.writeCoil(12, true);
        Write write = h.writes.getFirst();
        ModbusSlaveErrorResponseException error = mock(ModbusSlaveErrorResponseException.class);
        when(error.getExceptionCode()).thenReturn(ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS);
        write.failure().handle(new AsyncModbusFailure<>(write.request(), error));
        assertSame(error, failureOf(sequence));
        assertEquals(List.of(10, 12), h.writes.stream().map(Write::address).toList());
        h.writes.getLast().succeed();
        assertEquals(12, independent.get(5, TimeUnit.SECONDS).getRequest().getReference());
    }

    @Test
    void rawWriteChainWaitsForBothResponses() throws Exception {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        var sequence = actions.writeHoldingRegister(10, 42).thenCompose(r -> {
            assertEquals(10, r.getRequest().getReference());
            var second = actions.writeCoil(11, true);
            h.writes.getLast().succeed();
            return second;
        });
        assertEquals(1, h.writes.size());
        h.writes.getFirst().succeed();
        assertEquals(11, sequence.get(5, TimeUnit.SECONDS).getRequest().getReference());
        assertEquals(List.of(10, 11), h.writes.stream().map(Write::address).toList());
    }

    @Test
    void cancellingCallerFutureDoesNotAdvanceTheWireQueue() throws Exception {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        var first = actions.writeHoldingRegister(10, 42);
        assertTrue(first.cancel(false));
        var second = actions.writeCoil(11, true);
        assertEquals(1, h.writes.size());
        h.writes.getFirst().succeed();
        assertTrue(first.isCancelled());
        assertEquals(2, h.writes.size());
        assertFalse(second.isDone());
        h.writes.getLast().succeed();
        assertEquals(11, second.get(5, TimeUnit.SECONDS).getRequest().getReference());
    }

    @Test
    void rawActionsCheckEntireRangeBeforeQueueing() {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        assertThrows(IllegalArgumentException.class, () -> actions.writeCoil(-1, true));
        assertThrows(IllegalArgumentException.class, () -> actions.writeCoils(0, new boolean[0]));
        assertThrows(IllegalArgumentException.class, () -> actions.writeCoils(65535, new boolean[2]));
        assertThrows(IllegalArgumentException.class, () -> actions.writeCoils(0, new boolean[1969]));
        assertThrows(IllegalArgumentException.class, () -> actions.writeHoldingRegister(Integer.MAX_VALUE, 0));
        assertThrows(IllegalArgumentException.class, () -> actions.writeHoldingRegister(0, -1));
        assertThrows(IllegalArgumentException.class, () -> actions.writeHoldingRegisters(0, new int[] { 1, 65536 }));
        assertThrows(IllegalArgumentException.class, () -> actions.writeHoldingRegisters(0, new int[0]));
        assertThrows(IllegalArgumentException.class, () -> actions.writeHoldingRegisters(0, new int[124]));
        assertTrue(h.writes.isEmpty());
        assertFalse(actions.writeCoils(65536 - 1968, new boolean[1968]).isDone());
        h.writes.getFirst().succeed();
        assertFalse(actions.writeHoldingRegisters(65536 - 123, new int[123]).isDone());
        assertEquals(2, h.writes.size());
    }

    @Test
    void rawActionsRejectUnavailableHandlerAndDropPendingWritesOnDispose() {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        var running = actions.writeCoil(1, true);
        var waiting = actions.writeCoil(2, true);
        h.dispose();
        assertInstanceOf(IllegalStateException.class, failureOf(running));
        assertInstanceOf(IllegalStateException.class, failureOf(waiting));
        assertInstanceOf(IllegalStateException.class, failureOf(actions.writeCoil(3, true)));
        h.modbusInitialize();
        assertFalse(actions.writeCoil(4, true).isDone());
        assertFalse(actions.writeCoil(5, true).isDone());
        h.writes.getFirst().succeed();
        assertEquals(List.of(1, 4), h.writes.stream().map(Write::address).toList());
        h.writes.get(1).succeed();
        assertEquals(5, h.writes.getLast().address());

        actions.setThingHandler(null);
        assertInstanceOf(IllegalStateException.class, failureOf(actions.writeHoldingRegister(6, 1)));
    }

    @Test
    void rawActionsCheckAvailabilityAgainWhenDequeued() {
        RecordingHandler h = start(Map.of());
        GenericActions actions = actions(h);
        assertFalse(actions.writeCoil(1, true).isDone());
        assertFalse(actions.writeCoil(2, true).isDone());

        ThingStatusInfo offline = mock(ThingStatusInfo.class);
        when(offline.getStatus()).thenReturn(ThingStatus.OFFLINE);
        h.bridgeStatusChanged(offline);
        assertInstanceOf(IllegalStateException.class, failureOf(actions.writeCoil(3, true)));
        h.writes.getFirst().succeed();
        assertEquals(1, h.writes.size());
    }

    @Test
    void rawActionsReportImmediateSubmissionFailureAndKeepQueueUsable() {
        RecordingHandler h = new RecordingHandler(thing(Map.of())) {
            private boolean first = true;

            @Override
            public Future<?> submitOneTimeWrite(ModbusWriteRequestBlueprint request, ModbusWriteCallback resultCallback,
                    ModbusFailureCallback<ModbusWriteRequestBlueprint> failureCallback) {
                if (first) {
                    first = false;
                    throw new IllegalStateException("no connection");
                }
                return super.submitOneTimeWrite(request, resultCallback, failureCallback);
            }
        };
        handler = h;
        connect(h);
        GenericActions actions = actions(h);
        assertInstanceOf(IllegalStateException.class, failureOf(actions.writeHoldingRegister(1, 123)));
        assertFalse(actions.writeHoldingRegister(2, 42).isDone());
        assertEquals(2, h.writes.getFirst().address());
    }

    @Test
    void functionsForSeveralAndTriesOfWrites() {
        RecordingHandler h = start(Map.of("writeMultiple", true, "maxTries", 3, "writeMaxTries", 1),
                channel("register", "number", Map.of("address", 1, "write", "always")),
                channel("coil", "switch", Map.of("address", 1, "inputType", "coil", "write", "always")));
        command(h, "register", "1");
        h.writes.getLast().succeed();
        command(h, "coil", "ON");
        assertEquals(
                List.of(ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS, ModbusWriteFunctionCode.WRITE_MULTIPLE_COILS),
                h.writes.stream().map(w -> w.request().getFunctionCode()).toList());
        assertEquals(1, h.writes.getFirst().request().getMaxTries());
        assertEquals(3, h.polls.getFirst().request().getMaxTries());
    }

    @Test
    void readOnlyChannelIgnoresCommandsAndRefreshReadsOnce() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));

        h.handleCommand(new ChannelUID(THING_UID, "a"), new DecimalType(1));
        assertTrue(h.writes.isEmpty());

        h.handleCommand(new ChannelUID(THING_UID, "a"), RefreshType.REFRESH);
        assertEquals(1, h.oneTimePolls.size());
        Poll refresh = h.oneTimePolls.getFirst();
        refresh.callback().handle(registers(refresh.request(), 3));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(new DecimalType(3)));
    }

    @Test
    void resultsArrivingAfterDisposeAreIgnored() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));
        Poll poll = h.polls.getFirst();
        h.dispose();
        handler = null;

        poll.callback().handle(registers(poll.request(), 3));
        verify(callback, never()).stateUpdated(any(), any(State.class));
    }

    @Test
    void staleAcknowledgementAndFailureCannotUpdateReinitializedChannel() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 10, "write", "always")),
                timestamp("ack", "a", "write-success"), timestamp("error", "a", "write-error"));
        command(h, "a", "7");
        Write success = h.writes.getFirst();
        h.dispose();
        h.modbusInitialize();
        command(h, "a", "8");
        Write failure = h.writes.getLast();
        h.dispose();
        h.modbusInitialize();
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 9));
        command(h, "a", "10");
        command(h, "a", "11");

        success.succeed();
        failure.failure().handle(new AsyncModbusFailure<>(failure.request(), new ModbusSlaveIOException()));
        verifyStamped("ack", 0);
        verifyStamped("error", 0);
        verifyPosted("a", 9, 1);
        assertEquals(3, h.writes.size());
        h.writes.getLast().succeed();
        verifyStamped("ack", 1);
        assertEquals(11, h.writes.getLast().register(0));
    }

    @Test
    void replacingAChannelDropsItsPendingReadsAndWritesButKeepsOtherCommands() {
        Channel a = channel("a", "switch", Map.of("address", 10, "bit", 2, "write", "always"));
        RecordingHandler h = start(Map.of(), a, channel("b", "number", Map.of("address", 30, "write", "always")),
                timestamp("read", "a", "read-success"), timestamp("error", "a", "write-error"));
        h.handleCommand(a.getUID(), RefreshType.REFRESH);
        command(h, "a", "ON");
        command(h, "a", "OFF");
        command(h, "b", "12");
        assertEquals(2, h.oneTimePolls.size());
        a.getConfiguration().put("address", 20);
        h.channelLinked(a.getUID());
        waitFor(() -> h.polls.stream().anyMatch(p -> p.request().getReference() == 20));

        answerRead(h, 0, 0x40);
        verifyStamped("read", 0);
        answerRead(h, 1, 0x40);
        assertEquals(2, h.oneTimePolls.size());
        assertEquals(List.of(30), h.writes.stream().map(Write::address).toList());
        verifyStamped("error", 0);
        h.writes.getFirst().succeed();
        command(h, "a", "ON");
        assertEquals(20, h.oneTimePolls.getLast().request().getReference());
        answerRead(h, 2, 0x40);
        assertEquals(0x44, h.writes.getLast().register(0));
    }

    @Test
    void rejectsInvalidVerifyDelay() {
        RecordingHandler h = start(Map.of(), channel("negative", "number", Map.of("address", 1, "verifyDelay", -1)),
                channel("fraction", "number", Map.of("address", 2, "verifyDelay", new BigDecimal("0.0001"))),
                channel("overflow", "number", Map.of("address", 3, "verifyDelay", Long.MAX_VALUE)));
        assertTrue(h.polls.isEmpty());
        assertTrue(h.getThing().getStatusInfo().toString().contains("verifyDelay"));
    }

    @Test
    void verificationDelayStartsOnSuccessAndDoesNotHoldTheQueue() {
        RecordingHandler h = start(Map.of(),
                channel("slow", "number", Map.of("address", 10, "write", "always", "verify", true, "verifyDelay", 60)),
                channel("fast", "number", Map.of("address", 20, "write", "always", "verify", true, "verifyDelay", 0)),
                channel("off", "number", Map.of("address", 30, "write", "always", "verifyDelay", 0)));
        command(h, "slow", "1");
        command(h, "fast", "2");
        command(h, "off", "3");
        assertTrue(h.verifyJobs.isEmpty());
        h.writes.getFirst().succeed();
        assertTrue(h.verifyJobs.iterator().next().getDelay(java.util.concurrent.TimeUnit.SECONDS) > 50);
        h.writes.get(1).succeed();
        h.writes.get(2).succeed();
        waitFor(() -> !h.oneTimePolls.isEmpty());
        assertEquals(20, h.oneTimePolls.getFirst().request().getReference());
        assertEquals(2, h.verifyJobs.size());
    }

    @Test
    void verificationDelayDefaultsToHalfASecondAndAcceptsMilliseconds() {
        RecordingHandler h = start(Map.of(), channel("default", "number", Map.of("address", 1)),
                channel("custom", "number", Map.of("address", 2, "verifyDelay", new BigDecimal("1.125"))));
        Plan plan = Objects.requireNonNull(h.plan);
        assertEquals(500, ChannelInfo.millis(plan.channels.get("default").cfg().verifyDelay));
        assertEquals(1125, ChannelInfo.millis(plan.channels.get("custom").cfg().verifyDelay));
    }

    @Test
    void relinkingPreservesBothRefreshAndDelayedVerification() {
        Channel a = channel("a", "number", Map.of("address", 10, "write", "always", "verify", true));
        RecordingHandler h = start(Map.of(), a, timestamp("ack", "a", "write-success"));
        h.handleCommand(a.getUID(), RefreshType.REFRESH);
        command(h, "a", "8");

        clearInvocations(callback);
        h.channelLinked(a.getUID());
        verify(callback, timeout(TIMEOUT_MS)).isChannelLinked(a.getUID());
        answerRead(h, 0, 7);
        verifyPosted("a", 7, 1);
        h.writes.getFirst().succeed();
        verifyStamped("ack", 1);
        waitFor(() -> h.oneTimePolls.size() == 2);
        answerRead(h, 1, 8);
        verifyPosted("a", 8, 1);
    }

    @Test
    void staleProbeCannotReleaseTheProbeOfTheNewInitialization() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 10)));
        for (int generation = 0; generation < 2; generation++) {
            if (generation > 0) {
                h.dispose();
                h.modbusInitialize();
            }
            Poll regular = h.polls.getFirst();
            regular.callback().handle(registers(regular.request(), 1));
            for (int i = 0; i < 3; i++) {
                fail(regular, new ModbusSlaveIOException());
            }
        }
        assertEquals(2, h.oneTimePolls.size());
        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());
        fail(h.polls.getFirst(), new ModbusSlaveIOException());
        assertEquals(2, h.oneTimePolls.size());
        answerRead(h, 1, 2);
        verifyPosted("a", 2, 1);
    }

    @Test
    void reinitializeDoesNotDuplicatePolls() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));
        h.dispose();
        h.modbusInitialize();

        assertEquals(1, h.unregistered.size());
        assertEquals(1, h.polls.size());
    }

    /** Saving an items file reports every link of the file as removed and added. */
    @Test
    void sameLinksKeepThePollsRunning() throws InterruptedException {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 100)));
        List<Poll> before = List.copyOf(h.polls);
        assertEquals(2, before.size());

        for (String id : List.of("a", "b")) {
            h.channelUnlinked(new ChannelUID(THING_UID, id));
            h.channelLinked(new ChannelUID(THING_UID, id));
        }
        Thread.sleep(REPLAN_MS);

        assertEquals(before, h.polls);
        assertTrue(h.unregistered.isEmpty());
        Poll poll = before.getFirst();
        poll.callback().handle(registers(poll.request(), 7));
        verifyPosted("a", 7, 1);
    }

    @Test
    void renumberingAnAutomaticBlockKeepsItsScheduleAndCallbacks() {
        RecordingHandler h = start(Map.of(), channel("early", "number", Map.of("address", 1)),
                channel("late", "number", Map.of("address", 100)));
        Poll late = pollAt(h, 100);
        ChannelUID early = new ChannelUID(THING_UID, "early");
        when(callback.isChannelLinked(early)).thenReturn(false);
        h.channelUnlinked(early);

        waitFor(() -> "block1=holding 100+1 @30s [late]"
                .equals(h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_BLOCKS)));
        assertSame(late, pollAt(h, 100));
        assertEquals(1, h.unregistered.size());
        late.callback().handle(registers(late.request(), 7));
        verifyPosted("late", 7, 1);
    }

    @Test
    void unlinkingStopsOnlyThePollOfTheChannel() {
        // one block name with two intervals makes two blocks
        Thing thing = thing(Map.of(), channel("a", "number", Map.of("address", 1, "block", "x", "scanInterval", 5)),
                channel("b", "number", Map.of("address", 2, "block", "x", "scanInterval", 60)),
                timestamp("b-error", "b", "read-error"));
        RecordingHandler h = new RecordingHandler(thing) {
            @Override
            void stopPoll(ScheduledFuture<?> task) {
                Poll poll = tasks.get(task);
                // a request that is being sent is interrupted
                if (poll != null) {
                    fail(poll, new ModbusSlaveIOException());
                }
                super.stopPoll(task);
            }
        };
        handler = h;
        ChannelUID a = new ChannelUID(THING_UID, "a");
        ChannelUID b = new ChannelUID(THING_UID, "b");
        when(callback.isChannelLinked(any())).thenReturn(true);
        connect(h);
        List<Poll> before = List.copyOf(h.polls);

        when(callback.isChannelLinked(any())).thenReturn(false);
        when(callback.isChannelLinked(a)).thenReturn(true);
        h.channelUnlinked(b);

        waitFor(() -> !h.unregistered.isEmpty());
        assertEquals(List.of(2), h.unregistered.stream().map(p -> p.request().getReference()).toList());
        assertEquals(1, h.polls.size());
        assertTrue(before.contains(h.polls.getFirst()));
        verifyStamped("b-error", 0);
    }

    @Test
    void newItemGetsTheLastValue() throws InterruptedException {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)));
        ChannelUID a = new ChannelUID(THING_UID, "a");
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 7));
        h.channelLinked(a);
        verify(callback, timeout(TIMEOUT_MS).times(2)).stateUpdated(eq(a), eq(new DecimalType(7)));

        // the value of a channel without links gets old
        when(callback.isChannelLinked(a)).thenReturn(false);
        h.channelUnlinked(a);
        when(callback.isChannelLinked(a)).thenReturn(true);
        h.channelLinked(a);
        Thread.sleep(REPLAN_MS);
        verifyPosted("a", 7, 2);
    }

    @Test
    void staysUnknownUntilTheDeviceAnswers() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));
        assertEquals(ThingStatus.UNKNOWN, h.getThing().getStatus());

        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 3));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
    }

    @Test
    void rejectedSingleChannelTakesTheThingOffline() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));
        ModbusSlaveErrorResponseException error = mock(ModbusSlaveErrorResponseException.class);
        when(error.getExceptionCode()).thenReturn(ModbusSlaveErrorResponseException.ILLEGAL_DATA_ACCESS);
        fail(h.polls.getFirst(), error);
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
    }

    @Test
    void unreachableDeviceGoesOfflineAndKeepsItsBlocks() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 2)), channel("c", "number", Map.of("address", 3)),
                channel("d", "number", Map.of("address", 4)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1, 2, 3, 4));

        for (int i = 0; i < 10; i++) {
            fail(poll, new ModbusSlaveIOException());
        }

        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        assertNull(h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_SPLIT_POINTS));
        assertEquals(List.of(poll), h.polls);
    }

    @Test
    void writesCommandsToTheCommandAddressAndComparesWithTheState() {
        RecordingHandler h = start(Map.of(),
                channel("relay", "switch",
                        Map.of("address", 100, "bit", 0, "commandAddress", 101, "commandOn", 2, "commandOff", 1,
                                "write", "on-change")),
                channel("setpoint", "number", Map.of("inputType", "input", "address", 200, "commandAddress", 300,
                        "scale", new BigDecimal("0.1"), "write", "always")));
        assertEquals(2, h.polls.size());

        h.handleCommand(new ChannelUID(THING_UID, "relay"), OnOffType.ON);
        Poll read = h.oneTimePolls.getFirst();
        assertEquals(100, read.request().getReference());
        read.callback().handle(registers(read.request(), 0));
        Write write = h.writes.getFirst();
        assertEquals(101, write.request().getReference());
        assertEquals(2, write.register(0));
        write.succeed();

        h.handleCommand(new ChannelUID(THING_UID, "relay"), OnOffType.ON);
        Poll again = h.oneTimePolls.get(1);
        again.callback().handle(registers(again.request(), 1));
        assertEquals(1, h.writes.size());

        command(h, "setpoint", "21.5");
        waitFor(() -> h.writes.size() == 2);
        assertEquals(300, h.writes.get(1).request().getReference());
        assertEquals(215, h.writes.get(1).register(0));
    }

    @Test
    void comparesARegisterBitBeforeWritingACoil() {
        RecordingHandler h = start(Map.of("addressing", 1), channel("relay", "switch",
                Map.of("address", 101, "bit", 3, "commandType", "coil", "commandAddress", 201, "write", "on-change")));
        command(h, "relay", "ON");
        assertEquals(100, h.oneTimePolls.getFirst().request().getReference());
        answerRead(h, 0, 0x0008);
        assertTrue(h.writes.isEmpty());

        command(h, "relay", "ON");
        answerRead(h, 1, 0x0001);
        Write write = h.writes.getFirst();
        assertEquals(200, write.address());
        assertEquals(ModbusWriteFunctionCode.WRITE_COIL, write.request().getFunctionCode());
        assertTrue(((ModbusWriteCoilRequestBlueprint) write.request()).getCoils().getBit(0));
    }

    @Test
    void autoWritesACoilForADiscreteInput() {
        RecordingHandler h = start(Map.of(), channel("relay", "switch", Map.of("address", 1, "inputType",
                "discrete_input", "commandType", "auto", "commandAddress", 2, "write", "always")));
        command(h, "relay", "OFF");
        assertEquals(ModbusWriteFunctionCode.WRITE_COIL, h.writes.getFirst().request().getFunctionCode());
        assertEquals(2, h.writes.getFirst().address());
    }

    @Test
    void readsAndUpdatesOnlyTheCommandFieldAfterComparingTheState() {
        RecordingHandler h = start(Map.of(),
                channel("mode", "number",
                        Map.of("inputType", "input", "address", 100, "bit", 3, "bitLength", 2, "commandAddress", 200,
                                "commandBit", 6, "commandBitLength", 2, "write", "on-change")),
                channel("other", "number", Map.of("address", 300, "write", "always")));
        command(h, "mode", "2");
        answerRead(h, 0, 0x0010);
        assertTrue(h.writes.isEmpty());
        assertEquals(1, h.oneTimePolls.size());

        command(h, "mode", "2");
        command(h, "other", "5");
        assertEquals(ModbusReadFunctionCode.READ_INPUT_REGISTERS, h.oneTimePolls.get(1).request().getFunctionCode());
        answerRead(h, 1, 0x0008);
        assertTrue(h.writes.isEmpty());
        Poll target = h.oneTimePolls.get(2);
        assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, target.request().getFunctionCode());
        assertEquals(200, target.request().getReference());
        answerRead(h, 2, 0xAA55);
        assertEquals(200, h.writes.getFirst().address());
        assertEquals(0xAA95, h.writes.getFirst().register(0));
        h.writes.getFirst().succeed();
        assertEquals(300, h.writes.get(1).address());
    }

    @Test
    void readsAllCommandWordsEvenWhenTheStateIsACoil() {
        RecordingHandler h = start(Map.of(),
                channel("relay", "switch",
                        Map.of("inputType", "coil", "address", 5, "commandType", "holding", "commandAddress", 5,
                                "dataType", "uint32", "swap", "word", "commandBit", 17, "write", "always")));
        command(h, "relay", "ON");
        Poll target = h.oneTimePolls.getFirst();
        assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, target.request().getFunctionCode());
        assertEquals(2, target.request().getDataLength());
        answerRead(h, 0, 0x1111, 0x8000);
        Write write = h.writes.getFirst();
        assertEquals(ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS, write.request().getFunctionCode());
        assertEquals(0x1111, write.register(0));
        assertEquals(0x8002, write.register(1));
    }

    @Test
    void failedOrShortTargetReadNeverWritesEvenIfTheStateReadFailed() {
        RecordingHandler h = start(Map.of(),
                channel("relay", "switch", Map.of("address", 10, "dataType", "uint32", "commandAddress", 20,
                        "commandBit", 3, "write", "on-change")),
                channel("other", "number", Map.of("address", 30, "write", "always")));
        command(h, "relay", "ON");
        command(h, "relay", "ON");
        command(h, "other", "7");
        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());
        assertEquals(20, h.oneTimePolls.get(1).request().getReference());
        fail(h.oneTimePolls.get(1), new ModbusSlaveIOException());
        answerRead(h, 2, 0, 0);
        assertTrue(h.writes.isEmpty());
        answerRead(h, 3, 0);
        assertEquals(1, h.writes.size());
        assertEquals(30, h.writes.getFirst().address());
    }

    @Test
    void redundantCommandAddressKeepsTheReadField() {
        RecordingHandler h = start(Map.of(),
                channel("flag", "switch", Map.of("address", 3, "bit", 4, "commandAddress", 3, "write", "always")));
        command(h, "flag", "ON");
        answerRead(h, 0, 0xA00A);
        assertEquals(0xA01A, h.writes.getFirst().register(0));
    }

    @Test
    void independentFieldsInOneRegisterUseOneReadAndCompareTheState() {
        RecordingHandler h = start(Map.of(), channel("flag", "switch", Map.of("address", 3, "bit", 4, "commandBit", 8,
                "commandBitLength", 2, "commandOn", 2, "write", "on-change")));
        command(h, "flag", "ON");
        answerRead(h, 0, 0x0010);
        assertTrue(h.writes.isEmpty());
        command(h, "flag", "ON");
        answerRead(h, 1, 0xA10A);
        assertEquals(2, h.oneTimePolls.size());
        assertEquals(0xA20A, h.writes.getFirst().register(0));
    }

    @Test
    void writeOnlyFieldChecksTheValueAndReadsOnlyTheDestination() {
        RecordingHandler h = start(Map.of(), channel("mode", "number", Map.of("inputType", "input", "address", 12,
                "commandAddress", 12, "commandBit", 2, "commandBitLength", 2, "write", "only")));
        assertTrue(h.polls.isEmpty());
        command(h, "mode", "4");
        assertTrue(h.oneTimePolls.isEmpty());
        assertTrue(h.writes.isEmpty());
        command(h, "mode", "3");
        assertEquals(ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS,
                h.oneTimePolls.getFirst().request().getFunctionCode());
        answerRead(h, 0, 0xA002);
        assertEquals(0xA00E, h.writes.getFirst().register(0));
    }

    @Test
    void autoKeepsReadOnlyTablesReadableWithoutACommandAddress() {
        RecordingHandler h = start(Map.of(),
                channel("status", "number", Map.of("inputType", "input", "address", 2, "commandType", "auto")),
                channel("flag", "switch", Map.of("inputType", "discrete_input", "address", 3)));
        assertEquals(2, h.polls.size());
        command(h, "status", "1");
        command(h, "flag", "ON");
        assertTrue(h.oneTimePolls.isEmpty());
        assertTrue(h.writes.isEmpty());
    }

    @Test
    void rejectsInvalidCommandMappings() {
        RecordingHandler h = start(Map.of(), channel("ok", "number", Map.of("address", 1)),
                channel("unknown", "number", Map.of("address", 2, "commandType", "input", "write", "always")),
                channel("missing", "number", Map.of("address", 2, "commandType", "coil", "write", "always")),
                channel("coil", "switch",
                        Map.of("address", 2, "commandType", "coil", "commandAddress", 3, "commandBit", 1, "write",
                                "always")),
                channel("orphan", "number", Map.of("address", 2, "commandBitLength", 1, "write", "always")),
                channel("wide", "number",
                        Map.of("address", 2, "commandBit", 15, "commandBitLength", 2, "write", "always")),
                channel("float", "number",
                        Map.of("address", 2, "dataType", "float32", "commandBit", 1, "write", "always")),
                channel("overlap", "number",
                        Map.of("address", 2, "dataType", "uint32", "commandAddress", 3, "write", "always")),
                channel("end", "number",
                        Map.of("address", 2, "dataType", "uint32", "commandAddress", 65535, "write", "always")));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("unknown: unknown commandType"), description);
        assertTrue(description.contains("missing: writing to another table needs commandAddress"), description);
        assertTrue(description.contains("coil: commandBit needs holding"), description);
        assertTrue(description.contains("orphan: commandBitLength needs commandBit"), description);
        assertTrue(description.contains("wide: commandBit 15 with commandBitLength 2"), description);
        assertTrue(description.contains("float: commandBit needs an integer dataType"), description);
        assertTrue(description.contains("overlap: commandAddress overlaps"), description);
        assertTrue(description.contains("end: commandAddress outside"), description);
    }

    @Test
    void commandAddressNeedsWrite() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "commandAddress", 2)),
                channel("b", "number", Map.of("address", 3)));
        String description = h.getThing().getStatusInfo().getDescription();
        assertTrue(description != null && description.contains("commandAddress needs write"), description);
    }

    @Test
    void readsTheBlocksAgainWhenTheDeviceIsBack() {
        RecordingHandler h = start(Map.of(), channel("fast", "number", Map.of("address", 1)),
                channel("slow", "number", Map.of("inputType", "input", "address", 2, "scanInterval", 3600)));
        Poll fast = pollAt(h, 1);
        Poll slow = pollAt(h, 2);
        fast.callback().handle(registers(fast.request(), 1));
        slow.callback().handle(registers(slow.request(), 2));
        for (int i = 0; i < 3; i++) {
            fail(fast, new ModbusSlaveIOException());
            fail(slow, new ModbusSlaveIOException());
        }
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "slow")), eq(UnDefType.UNDEF));
        int before = h.oneTimePolls.size();

        fast.callback().handle(registers(fast.request(), 1));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertEquals(before + 1, h.oneTimePolls.size());
        Poll again = h.oneTimePolls.getLast();
        assertEquals(slow.request().getFunctionCode(), again.request().getFunctionCode());
        again.callback().handle(registers(again.request(), 3));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "slow")), eq(new DecimalType(3)));
        assertEquals(before + 1, h.oneTimePolls.size());
    }

    private static Poll pollAt(RecordingHandler h, int address) {
        return h.polls.stream().filter(p -> p.request().getReference() == address).findFirst().orElseThrow();
    }

    @Test
    void goesOfflineAfterThreeFailuresAndAFailedCheck() {
        RecordingHandler h = start(Map.of(), channel("fast", "number", Map.of("address", 1)),
                channel("slow", "number", Map.of("address", 1000, "scanInterval", 3600)));
        Poll fast = pollAt(h, 1);
        Poll slow = pollAt(h, 1000);
        fast.callback().handle(registers(fast.request(), 1));
        slow.callback().handle(registers(slow.request(), 2));

        fail(fast, new ModbusSlaveIOException());
        fail(fast, new ModbusSlaveIOException());
        assertTrue(h.oneTimePolls.isEmpty());
        fail(fast, new ModbusSlaveIOException());
        assertEquals(1, h.oneTimePolls.size());
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());

        fail(h.oneTimePolls.getFirst(), new ModbusSlaveIOException());
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "slow")), eq(UnDefType.UNDEF));
        fail(fast, new ModbusSlaveIOException());
        assertEquals(1, h.oneTimePolls.size());

        fast.callback().handle(registers(fast.request(), 1));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertEquals(1000, h.oneTimePolls.get(1).request().getReference());
    }

    @Test
    void oneBadBlockDoesNotTakeTheThingOffline() {
        RecordingHandler h = start(Map.of(), channel("good", "number", Map.of("address", 1, "scanInterval", 60)),
                channel("bad", "number", Map.of("address", 1000)));
        Poll good = pollAt(h, 1);
        Poll bad = pollAt(h, 1000);
        good.callback().handle(registers(good.request(), 1));
        bad.callback().handle(registers(bad.request(), 2));
        for (int i = 0; i < 3; i++) {
            fail(bad, new ModbusSlaveIOException());
        }
        Poll check = h.oneTimePolls.getFirst();
        check.callback().handle(registers(check.request(), 1));
        fail(bad, new ModbusSlaveIOException());
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
        assertEquals(1, h.oneTimePolls.size());
        verify(callback, never()).stateUpdated(eq(new ChannelUID(THING_UID, "good")), eq(UnDefType.UNDEF));
    }

    @Test
    void silentBlocksThatNeverAnsweredDoNotCount() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1, "scanInterval", 60)),
                channel("b", "number", Map.of("address", 1000)), channel("c", "number", Map.of("address", 2000)),
                channel("d", "number", Map.of("address", 3000)));
        Poll a = pollAt(h, 1);
        a.callback().handle(registers(a.request(), 1));
        for (int i = 0; i < 2; i++) {
            fail(pollAt(h, 1000), new ModbusSlaveIOException());
            fail(pollAt(h, 2000), new ModbusSlaveIOException());
            fail(pollAt(h, 3000), new ModbusSlaveIOException());
        }
        assertTrue(h.oneTimePolls.isEmpty());
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
    }

    @Test
    void goesOfflineAfterThreeFailuresIfNothingAnsweredYet() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 1000)), channel("c", "number", Map.of("address", 2000)),
                channel("d", "number", Map.of("address", 3000)));
        fail(pollAt(h, 1), new ModbusSlaveIOException());
        fail(pollAt(h, 1000), new ModbusSlaveIOException());
        assertEquals(ThingStatus.UNKNOWN, h.getThing().getStatus());
        fail(pollAt(h, 2000), new ModbusSlaveIOException());
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        assertTrue(h.oneTimePolls.isEmpty());
    }

    @Test
    void deviceThatDoesNotAnswerItsGatewayKeepsItsBlocks() {
        ModbusSlaveErrorResponseException error = mock(ModbusSlaveErrorResponseException.class);
        when(error.getExceptionCode())
                .thenReturn(ModbusSlaveErrorResponseException.GATEWAY_TARGET_DEVICE_FAILED_TO_RESPOND);
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 2)));
        Poll poll = h.polls.getFirst();
        for (int i = 0; i < 3; i++) {
            fail(poll, error);
        }
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        assertNull(h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_SPLIT_POINTS));
        assertEquals(1, h.polls.size());
    }

    @Test
    void keepsTheLastValueIfConfigured() {
        RecordingHandler h = start(Map.of("errorPolicy", "keepLast"), channel("a", "number", Map.of("address", 1)));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 1));
        for (int i = 0; i < 5; i++) {
            fail(poll, new ModbusSlaveIOException());
        }
        assertEquals(ThingStatus.OFFLINE, h.getThing().getStatus());
        verify(callback, never()).stateUpdated(any(), eq(UnDefType.UNDEF));
        poll.callback().handle(registers(poll.request(), 0));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "a")), eq(new DecimalType(0)));
        assertEquals(ThingStatus.ONLINE, h.getThing().getStatus());
    }

    @Test
    void gatewayErrorsDoNotSplitBlocksEvenIfAnotherBlockAnswers() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 2)), channel("other", "number", Map.of("address", 100)));
        Poll failed = pollAt(h, 1);
        Poll other = pollAt(h, 100);
        ModbusSlaveErrorResponseException error = mock(ModbusSlaveErrorResponseException.class);
        for (int i = 0; i < 4; i++) {
            when(error.getExceptionCode())
                    .thenReturn(i % 2 == 0 ? ModbusSlaveErrorResponseException.GATEWAY_PATH_UNVAVAILABLE
                            : ModbusSlaveErrorResponseException.GATEWAY_TARGET_DEVICE_FAILED_TO_RESPOND);
            fail(failed, error);
            other.callback().handle(registers(other.request(), 1));
        }

        assertNull(h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_SPLIT_POINTS));
        assertEquals(2, h.polls.size());
    }

    @Test
    void silentBlockIsSplitWhileOtherBlocksAnswer() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 1)),
                channel("b", "number", Map.of("address", 2)), channel("other", "number", Map.of("address", 100)));
        Poll silent = h.polls.stream().filter(p -> p.request().getReference() == 1).findFirst().orElseThrow();
        Poll other = h.polls.stream().filter(p -> p.request().getReference() == 100).findFirst().orElseThrow();

        fail(silent, new ModbusSlaveIOException());
        other.callback().handle(registers(other.request(), 1));
        fail(silent, new ModbusSlaveIOException());
        fail(silent, new ModbusSlaveIOException());

        waitFor(() -> "holding:2"
                .equals(h.getThing().getProperties().get(GenericBindingConstants.PROPERTY_SPLIT_POINTS)));
    }

    /**
     * Core strips the unit of a command if the channel accepts a plain Number, so that "2.5 kW" would be written to a
     * register in W as 2.5.
     */
    @Test
    void channelWithUnitAcceptsItemsOfItsDimension() {
        RecordingHandler h = start(Map.of(),
                channel("power", "number", Map.of("address", 1, "unit", "W", "write", "always")),
                channel("plain", "number", Map.of("address", 2)), channel("enable", "switch", Map.of("address", 3)));

        assertEquals("Number:Power", acceptedItemType(h, "power"));
        assertEquals("Number", acceptedItemType(h, "plain"));
        assertEquals("Switch", acceptedItemType(h, "enable"));
    }

    /** This is how a channel arrives that a file declares with itemType and itemDimension. */
    private static Channel untyped(String id, String itemType, Map<String, Object> config) {
        return ChannelBuilder.create(new ChannelUID(THING_UID, id), itemType)
                .withConfiguration(new Configuration(config)).build();
    }

    @Test
    void channelsDeclaredByItemTypeGetTheirChannelType() {
        RecordingHandler h = start(Map.of(), untyped("power", "Number:Power", Map.of("address", 1, "unit", "kW")),
                untyped("count", "Number", Map.of("address", 2)), untyped("pump", "Switch", Map.of("address", 3)),
                untyped("energy", "Number:Energy", Map.of("address", 4, "unit", "kW")),
                untyped("temperature", "Number:Temperature", Map.of("address", 5)),
                untyped("color", "Color", Map.of("address", 6)));

        assertEquals("modbus:number", channelType(h, "power"));
        assertEquals("Number:Power", acceptedItemType(h, "power"));
        assertEquals("modbus:number", channelType(h, "count"));
        assertEquals("modbus:switch", channelType(h, "pump"));

        assertEquals(1, h.polls.size());
        Poll poll = h.polls.getFirst();
        assertEquals(3, poll.request().getDataLength());
        poll.callback().handle(registers(poll.request(), 1, 2, 3));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("energy: unit does not match item type Number:Energy"), description);
        assertTrue(description.contains("temperature: unit does not match item type Number:Temperature"), description);
        assertTrue(description.contains("color: unsupported item type Color"), description);
    }

    /** Core rejects the whole update of a Thing if a parameter of one channel is invalid. */
    @Test
    void invalidParameterSkipsOnlyItsChannel() {
        ConfigValidationException error = mock(ConfigValidationException.class);
        when(error.getValidationMessages()).thenReturn(Map.of("address", "too large"));
        doThrow(error).when(callback).validateConfigurationParameters(
                argThat((Channel c) -> "bad".equals(c.getUID().getId()) && c.getChannelTypeUID() != null), any());
        RecordingHandler h = start(Map.of(), untyped("bad", "Number", Map.of("address", 99999)),
                untyped("good", "Number", Map.of("address", 1, "nanValue", 32768)));

        assertEquals("modbus:number", channelType(h, "good"));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0x8000));
        verify(callback).stateUpdated(eq(new ChannelUID(THING_UID, "good")), eq(UnDefType.UNDEF));
        String description = String.valueOf(h.getThing().getStatusInfo().getDescription());
        assertTrue(description.contains("bad: {address=too large}"), description);
    }

    private static String channelType(RecordingHandler h, String id) {
        return String.valueOf(Objects.requireNonNull(h.getThing().getChannel(id)).getChannelTypeUID());
    }

    private static @Nullable String acceptedItemType(RecordingHandler h, String id) {
        return Objects.requireNonNull(h.getThing().getChannel(id)).getAcceptedItemType();
    }

    private static void fail(Poll poll, Exception cause) {
        poll.failure().handle(new AsyncModbusFailure<>(poll.request(), cause));
    }

    /** Handler whose fixed-rate polls run on the real scheduler and record the requests they send. */
    private static class ScheduledPollHandler extends GenericDeviceHandler {
        final List<CompletableFuture<Boolean>> sent = new CopyOnWriteArrayList<>();
        volatile boolean answer;

        ScheduledPollHandler() {
            super(thing(Map.of()), new GenericStateDescriptionProvider());
        }

        @Override
        public Future<?> submitOneTimePoll(ModbusReadRequestBlueprint request, ModbusReadCallback resultCallback,
                ModbusFailureCallback<ModbusReadRequestBlueprint> failureCallback) {
            CompletableFuture<Boolean> future = new CompletableFuture<>();
            if (answer) {
                future.complete(true);
            }
            sent.add(future);
            return future;
        }
    }

    @Test
    void fixedRatePollSkipsCyclesWhileThePreviousReadIsRunning() throws InterruptedException {
        ScheduledPollHandler h = new ScheduledPollHandler();
        ModbusReadRequestBlueprint request = new ModbusReadRequestBlueprint(1,
                ModbusReadFunctionCode.READ_MULTIPLE_REGISTERS, 0, 1, 1);
        ScheduledFuture<?> poll = h.startPoll(request, 20, 0, r -> {
        }, f -> {
        });
        try {
            waitFor(() -> h.sent.size() == 1);
            // many cycles pass while the first read is still running
            Thread.sleep(200);
            assertEquals(1, h.sent.size());

            h.answer = true;
            h.sent.getFirst().complete(true);
            waitFor(() -> h.sent.size() >= 4);
        } finally {
            h.stopPoll(poll);
        }
        assertTrue(poll.isCancelled());
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) {
        long end = System.currentTimeMillis() + TIMEOUT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                Assertions.fail("condition not met within " + TIMEOUT_MS + " ms");
            }
            Thread.onSpinWait();
        }
    }
}

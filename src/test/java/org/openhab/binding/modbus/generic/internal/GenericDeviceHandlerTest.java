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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.io.transport.modbus.AsyncModbusFailure;
import org.openhab.core.io.transport.modbus.AsyncModbusReadResult;
import org.openhab.core.io.transport.modbus.AsyncModbusWriteResult;
import org.openhab.core.io.transport.modbus.ModbusFailureCallback;
import org.openhab.core.io.transport.modbus.ModbusReadCallback;
import org.openhab.core.io.transport.modbus.ModbusReadFunctionCode;
import org.openhab.core.io.transport.modbus.ModbusReadRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.ModbusResponse;
import org.openhab.core.io.transport.modbus.ModbusWriteCallback;
import org.openhab.core.io.transport.modbus.ModbusWriteFunctionCode;
import org.openhab.core.io.transport.modbus.ModbusWriteRegisterRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRequestBlueprint;
import org.openhab.core.io.transport.modbus.PollTask;
import org.openhab.core.io.transport.modbus.exception.ModbusSlaveErrorResponseException;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.ChannelBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;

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

    record Poll(ModbusReadRequestBlueprint request, ModbusReadCallback callback,
            ModbusFailureCallback<ModbusReadRequestBlueprint> failure) {
    }

    record Write(ModbusWriteRequestBlueprint request, ModbusWriteCallback callback) {
    }

    /** Handler that records the Modbus requests instead of sending them to a bridge. */
    static class RecordingHandler extends GenericDeviceHandler {
        final List<Poll> polls = new CopyOnWriteArrayList<>();
        final List<Poll> unregistered = new CopyOnWriteArrayList<>();
        final List<Poll> oneTimePolls = new CopyOnWriteArrayList<>();
        final List<Write> writes = new CopyOnWriteArrayList<>();

        RecordingHandler(Thing thing) {
            super(thing);
        }

        @Override
        public int getSlaveId() {
            return 1;
        }

        @Override
        public PollTask registerRegularPoll(ModbusReadRequestBlueprint request, long pollPeriodMillis,
                long initialDelayMillis, ModbusReadCallback resultCallback,
                ModbusFailureCallback<ModbusReadRequestBlueprint> failureCallback) {
            Poll poll = new Poll(request, resultCallback, failureCallback);
            polls.add(poll);
            PollTask task = mock(PollTask.class);
            when(task.getRequest()).thenReturn(request);
            return task;
        }

        @Override
        public boolean unregisterRegularPoll(PollTask task) {
            polls.stream().filter(p -> p.request() == task.getRequest()).findFirst().ifPresent(p -> {
                polls.remove(p);
                unregistered.add(p);
            });
            return true;
        }

        @Override
        public Future<?> submitOneTimePoll(ModbusReadRequestBlueprint request, ModbusReadCallback resultCallback,
                ModbusFailureCallback<ModbusReadRequestBlueprint> failureCallback) {
            oneTimePolls.add(new Poll(request, resultCallback, failureCallback));
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public Future<?> submitOneTimeWrite(ModbusWriteRequestBlueprint request, ModbusWriteCallback resultCallback,
                ModbusFailureCallback<ModbusWriteRequestBlueprint> failureCallback) {
            writes.add(new Write(request, resultCallback));
            return CompletableFuture.completedFuture(null);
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
        return ChannelBuilder.create(new ChannelUID(THING_UID, id))
                .withType(new ChannelTypeUID("modbus", "generic-" + kind)).withConfiguration(new Configuration(config))
                .build();
    }

    private RecordingHandler start(Map<String, Object> thingConfig, Channel... channels) {
        Thing thing = ThingBuilder.create(GenericBindingConstants.THING_TYPE_GENERIC, THING_UID)
                .withConfiguration(new Configuration(thingConfig)).withChannels(channels).build();
        RecordingHandler h = new RecordingHandler(thing);
        handler = h;
        when(callback.isChannelLinked(any())).thenReturn(true);
        doAnswer(inv -> {
            thing.setStatusInfo(inv.getArgument(1));
            return null;
        }).when(callback).statusUpdated(any(), any());
        h.setCallback(callback);
        h.modbusInitialize();
        return h;
    }

    private static AsyncModbusReadResult registers(ModbusReadRequestBlueprint request, int... values) {
        return new AsyncModbusReadResult(request, new ModbusRegisterArray(values));
    }

    private static AsyncModbusWriteResult written(ModbusWriteRequestBlueprint request) {
        return new AsyncModbusWriteResult(request, mock(ModbusResponse.class));
    }

    @Test
    void mergesNeighboursIntoOneRequestAndDecodes() {
        RecordingHandler h = start(Map.of(),
                channel("soc", "number", Map.of("address", 100, "dataType", "uint16", "unitOfMeasurement", "%")),
                channel("temp", "number", Map.of("address", 101, "dataType", "int16", "scale", new BigDecimal("0.1"),
                        "unitOfMeasurement", "°C")));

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
    void invalidChannelIsReportedAndOthersArePolled() {
        RecordingHandler h = start(Map.of(), channel("good", "number", Map.of("address", 1)),
                channel("bad", "number", Map.of("dataType", "int16")));

        assertEquals(1, h.polls.size());
        ThingStatusInfo status = h.getThing().getStatusInfo();
        assertEquals(ThingStatus.ONLINE, status.getStatus());
        assertTrue(String.valueOf(status.getDescription()).contains("bad: address missing"));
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
    void onChangeSkipsValuesTheRegisterAlreadyHolds() {
        Map<String, Object> onChange = Map.of("address", 200, "dataType", "uint16", "write", "on-change");
        RecordingHandler h = start(Map.of(), channel("a", "number", onChange), channel("b", "number", onChange));
        Poll poll = h.polls.getFirst();
        poll.callback().handle(registers(poll.request(), 0));

        h.handleCommand(new ChannelUID(THING_UID, "a"), new DecimalType(0));
        assertTrue(h.writes.isEmpty());

        h.handleCommand(new ChannelUID(THING_UID, "a"), new DecimalType(7));
        assertEquals(1, h.writes.size());
        Write write = h.writes.getFirst();
        ModbusWriteRegisterRequestBlueprint request = (ModbusWriteRegisterRequestBlueprint) write.request();
        assertEquals(ModbusWriteFunctionCode.WRITE_SINGLE_REGISTER, request.getFunctionCode());
        assertEquals(200, request.getReference());
        assertEquals(7, request.getRegisters().getRegister(0));
        write.callback().handle(written(request));

        // the other channel on the same register knows the new content
        h.handleCommand(new ChannelUID(THING_UID, "b"), new DecimalType(7));
        assertEquals(1, h.writes.size());
    }

    @Test
    void alwaysWritesScaledQuantityAndVerifies() {
        RecordingHandler h = start(Map.of(), channel("power", "number", Map.of("address", 300, "dataType", "int32",
                "scale", new BigDecimal("0.1"), "unitOfMeasurement", "W", "write", "always", "verify", true)));

        h.handleCommand(new ChannelUID(THING_UID, "power"), QuantityType.valueOf("-0.1 kW"));
        Write write = h.writes.getFirst();
        ModbusWriteRegisterRequestBlueprint request = (ModbusWriteRegisterRequestBlueprint) write.request();
        assertEquals(ModbusWriteFunctionCode.WRITE_MULTIPLE_REGISTERS, request.getFunctionCode());
        assertEquals(0xFFFF, request.getRegisters().getRegister(0));
        assertEquals(0xFC18, request.getRegisters().getRegister(1));

        write.callback().handle(written(request));
        waitFor(() -> h.oneTimePolls.size() == 1);
        assertEquals(300, h.oneTimePolls.getFirst().request().getReference());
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
    void reinitializeDoesNotDuplicatePolls() {
        RecordingHandler h = start(Map.of(), channel("a", "number", Map.of("address", 5)));
        h.dispose();
        h.modbusInitialize();
        h.channelLinked(new ChannelUID(THING_UID, "a"));

        waitFor(() -> h.unregistered.size() == 1);
        assertEquals(1, h.polls.size());
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) {
        long end = System.currentTimeMillis() + TIMEOUT_MS;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                fail("condition not met within " + TIMEOUT_MS + " ms");
            }
            Thread.onSpinWait();
        }
    }
}

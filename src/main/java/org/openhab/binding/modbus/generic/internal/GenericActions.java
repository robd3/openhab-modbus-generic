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

import java.util.concurrent.CompletableFuture;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.io.transport.modbus.AsyncModbusWriteResult;
import org.openhab.core.io.transport.modbus.BitArray;
import org.openhab.core.io.transport.modbus.ModbusRegisterArray;
import org.openhab.core.io.transport.modbus.ModbusWriteCoilRequestBlueprint;
import org.openhab.core.io.transport.modbus.ModbusWriteRegisterRequestBlueprint;
import org.openhab.core.thing.binding.ThingActions;
import org.openhab.core.thing.binding.ThingActionsScope;
import org.openhab.core.thing.binding.ThingHandler;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ServiceScope;

/**
 * Raw writes from scripts to zero-based protocol addresses, independent of channel configuration.
 * The future completes with the protocol response or fails with the cause of the write failure.
 *
 * @author Sami Salonen - Initial contribution
 */
@NonNullByDefault
@Component(scope = ServiceScope.PROTOTYPE, service = GenericActions.class)
@ThingActionsScope(name = GenericBindingConstants.BINDING_ID)
public class GenericActions implements ThingActions {
    private static final int MAX_COILS = 1968;
    private static final int MAX_REGISTERS = 123;

    private volatile @Nullable GenericDeviceHandler handler;

    @Override
    public void setThingHandler(@Nullable ThingHandler handler) {
        this.handler = handler instanceof GenericDeviceHandler device ? device : null;
    }

    @Override
    public @Nullable ThingHandler getThingHandler() {
        return handler;
    }

    /** Writes a single coil with FC05. */
    public CompletableFuture<AsyncModbusWriteResult> writeCoil(int address, boolean value) {
        return writeCoils(address, new boolean[] { value }, false);
    }

    /** Writes consecutive coils with FC15, even for one element. */
    public CompletableFuture<AsyncModbusWriteResult> writeCoils(int address, boolean[] values) {
        return writeCoils(address, values, true);
    }

    private CompletableFuture<AsyncModbusWriteResult> writeCoils(int address, boolean[] values, boolean multiple) {
        checkRange(address, values.length, MAX_COILS);
        GenericDeviceHandler device = handler;
        return device == null ? unavailable()
                : device.enqueueRawWrite((slave, tries) -> new ModbusWriteCoilRequestBlueprint(slave, address,
                        new BitArray(values), multiple, tries));
    }

    /** Writes a single unsigned word with FC06. */
    public CompletableFuture<AsyncModbusWriteResult> writeHoldingRegister(int address, int value) {
        return writeHoldingRegisters(address, new int[] { value }, false);
    }

    /** Writes consecutive unsigned words with FC16, even for one element. */
    public CompletableFuture<AsyncModbusWriteResult> writeHoldingRegisters(int address, int[] values) {
        return writeHoldingRegisters(address, values, true);
    }

    private CompletableFuture<AsyncModbusWriteResult> writeHoldingRegisters(int address, int[] values,
            boolean multiple) {
        checkRange(address, values.length, MAX_REGISTERS);
        for (int value : values) {
            if (value < 0 || value > 65535) {
                throw new IllegalArgumentException("Holding register value must be in 0..65535");
            }
        }
        GenericDeviceHandler device = handler;
        return device == null ? unavailable()
                : device.enqueueRawWrite((slave, tries) -> new ModbusWriteRegisterRequestBlueprint(slave, address,
                        new ModbusRegisterArray(values), multiple, tries));
    }

    static CompletableFuture<AsyncModbusWriteResult> unavailable() {
        return CompletableFuture.failedFuture(new IllegalStateException("Generic Thing unavailable"));
    }

    private static void checkRange(int address, int length, int maxLength) {
        if (length < 1 || length > maxLength) {
            throw new IllegalArgumentException("Write length must be in 1.." + maxLength);
        }
        if (address < 0 || address > 65536 - length) {
            throw new IllegalArgumentException("All addresses must be in 0..65535");
        }
    }
}

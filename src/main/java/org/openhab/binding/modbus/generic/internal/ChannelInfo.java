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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import javax.measure.Unit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.GenericHandlerBase.ErrorPolicy;
import org.openhab.binding.modbus.generic.internal.ValueCodec.BitField;
import org.openhab.binding.modbus.generic.internal.ValueCodec.DataType;
import org.openhab.binding.modbus.generic.internal.ValueCodec.Swap;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.io.transport.modbus.ModbusReadFunctionCode;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.util.UnitUtils;

/**
 * Channel configuration after validation and defaulting.
 *
 * @param properties snapshot of the channel configuration, used to retain unchanged channels during a re-plan
 * @param start protocol address, i.e. the configured address minus {@link DeviceConfig#addressing}
 * @param length number of registers, or bits for coils and discrete inputs
 * @param bits the configured part of the value, or null for the whole value
 * @param intervalMs 0 if the channel is not polled
 * @param errorPolicy effective read error policy
 * @param updateUnchangedIntervalMs minimum time between identical updates, 0 to post every reading
 * @param commandType the resolved destination table
 * @param commandStart the protocol address that commands are written to
 * @param commandBits explicit command field, or null to use the default for the destination
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
record ChannelInfo(ChannelUID uid, Kind kind, Map<String, Object> properties, RegisterConfig cfg, String inputType,
        int start, int length, DataType type, Swap swap, @Nullable BitField bits, long intervalMs,
        ErrorPolicy errorPolicy, long updateUnchangedIntervalMs, @Nullable Unit<?> unit, WriteMode writeMode,
        Map<BigDecimal, String> options, String commandType, int commandStart, @Nullable BitField commandBits) {

    private static final long MIN_INTERVAL_MS = 10;

    /** The same numeric address in two tables still needs two different read requests. */
    boolean separateCommand() {
        return commandStart != start || !inputType.equals(commandType);
    }

    /** Inherit the state field only when writing back to the same holding registers. */
    @Nullable
    BitField writeBits() {
        if (!"holding".equals(commandType)) {
            return null;
        }
        return commandBits != null || separateCommand() ? commandBits : ownBits();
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

    enum Kind {
        NUMBER,
        SWITCH,
        CONTACT,
        DIMMER,
        ROLLERSHUTTER,
        STRING;

        static Kind of(@Nullable ChannelTypeUID type) {
            if (type == null || !BINDING_ID.equals(type.getBindingId())) {
                throw new IllegalArgumentException("unsupported channel type " + type);
            }
            try {
                return valueOf(type.getId().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("unsupported channel type " + type, e);
            }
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

    /**
     * Validates a channel configuration and fills in the Thing defaults.
     *
     * @throws IllegalArgumentException if the configuration is invalid
     */
    static ChannelInfo resolve(Channel ch, DeviceConfig cfg, @Nullable ChannelInfo previous) {
        Kind kind = Kind.of(ch.getChannelTypeUID());
        Map<String, Object> properties = ch.getConfiguration().getProperties();
        if (previous != null && previous.kind == kind && previous.properties.equals(properties)) {
            return previous;
        }
        RegisterConfig rc = new Configuration(properties).as(RegisterConfig.class);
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
        if (start > 65536 - length) {
            throw new IllegalArgumentException("read extends beyond address 65535");
        }
        String swap = rc.swap;
        BigDecimal interval = rc.scanInterval;
        long intervalMs = millis(interval != null ? interval : cfg.scanInterval);
        if (intervalMs < MIN_INTERVAL_MS && (interval != null ? interval : cfg.scanInterval).signum() != 0) {
            throw new IllegalArgumentException("scanInterval must be 0 or at least 0.01");
        }
        if (rc.verifyDelay.signum() < 0 || rc.verifyDelay.compareTo(BigDecimal.valueOf(Long.MAX_VALUE, 3)) > 0
                || rc.verifyDelay.stripTrailingZeros().scale() > 3) {
            throw new IllegalArgumentException("verifyDelay must be non-negative with millisecond precision");
        }
        String policy = rc.errorPolicy;
        ErrorPolicy errorPolicy = RegisterConfig.parseOption(ErrorPolicy.class, "errorPolicy",
                policy != null && !policy.isBlank() ? policy : cfg.errorPolicy);
        BigDecimal repeat = rc.updateUnchangedInterval;
        if (repeat != null && repeat.signum() < 0) {
            throw new IllegalArgumentException("updateUnchangedInterval must be at least 0");
        }
        WriteMode writeMode = WriteMode.parse(rc.write);
        if (type == DataType.HEX) {
            if (kind != Kind.STRING || BlockPlanner.isBitType(inputType) || writeMode != WriteMode.NEVER) {
                throw new IllegalArgumentException(
                        "hex needs a read-only String channel on holding or input registers");
            }
            if (start > 65536 - length) {
                throw new IllegalArgumentException("hex extends beyond the register table");
            }
        }
        Unit<?> unit = null;
        String unitText = rc.unit;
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
        BigDecimal min = rc.min;
        BigDecimal max = rc.max;
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new IllegalArgumentException("min is above max");
        }
        BitField bits = BlockPlanner.isBitType(inputType) ? null
                : bitField(type, "bit", rc.bit, "bitLength", rc.bitLength);
        Integer commandAddress = rc.commandAddress;
        String commandType = resolveCommandType(rc, inputType, writeMode);
        int commandStart = commandAddress == null ? start : commandAddress - cfg.addressing;
        if (writeMode != WriteMode.NEVER) {
            int width = "coil".equals(commandType) ? 1 : type.registers;
            if (commandStart < 0 || commandStart > 65536 - width) {
                throw new IllegalArgumentException("commandAddress outside the table");
            }
            if ("holding".equals(inputType) && "holding".equals(commandType) && start != commandStart
                    && Math.abs(commandStart - start) < width) {
                throw new IllegalArgumentException("commandAddress overlaps part of the state");
            }
        }
        Integer commandLength = rc.commandBitLength;
        if (commandLength != null && rc.commandBit == null) {
            throw new IllegalArgumentException("commandBitLength needs commandBit");
        }
        if (rc.commandBit != null && (!"holding".equals(commandType) || factor != null)) {
            throw new IllegalArgumentException("commandBit needs holding registers without registerFactor");
        }
        BitField commandBits = bitField(type, "commandBit", rc.commandBit, "commandBitLength",
                commandLength == null ? 1 : commandLength);
        return new ChannelInfo(ch.getUID(), kind, properties, rc, inputType, start, length, type,
                Swap.parse(swap != null && !swap.isBlank() ? swap : cfg.swap), bits,
                writeMode == WriteMode.ONLY ? 0 : intervalMs, errorPolicy,
                millis(repeat != null ? repeat : cfg.updateUnchangedInterval), unit, writeMode,
                parseOptions(rc.options), commandType, commandStart, commandBits);
    }

    private static String resolveCommandType(RegisterConfig rc, String inputType, WriteMode writeMode) {
        String commandType = rc.commandType.trim().toLowerCase(Locale.ROOT);
        if (writeMode == WriteMode.NEVER) {
            if (rc.commandAddress != null) {
                throw new IllegalArgumentException("commandAddress needs write");
            }
            if (!"auto".equals(commandType) || rc.commandBit != null || rc.commandBitLength != null) {
                throw new IllegalArgumentException("command mapping needs write");
            }
        }
        if ("auto".equals(commandType)) {
            commandType = BlockPlanner.isBitType(inputType) ? "coil" : "holding";
        } else if (!"holding".equals(commandType) && !"coil".equals(commandType)) {
            throw new IllegalArgumentException("unknown commandType " + rc.commandType);
        }
        if (rc.commandAddress == null && writeMode != WriteMode.NEVER && !commandType.equals(inputType)) {
            throw new IllegalArgumentException("writing to another table needs commandAddress");
        }
        return commandType;
    }

    static long millis(BigDecimal seconds) {
        return seconds.movePointRight(3).longValue();
    }

    private static @Nullable BitField bitField(DataType type, String name, @Nullable Integer bit, String lengthName,
            int length) {
        if (bit == null) {
            if (length != 1) {
                throw new IllegalArgumentException(lengthName + " needs " + name);
            }
            return null;
        }
        if (type.addressableBits() == 0) {
            throw new IllegalArgumentException(name + " needs an integer dataType");
        }
        if (bit < 0 || length < 1 || bit > type.addressableBits() - length) {
            throw new IllegalArgumentException(name + " " + bit + " with " + lengthName + " " + length
                    + " is outside of " + type.name().toLowerCase(Locale.ROOT));
        }
        return new BitField(bit, length);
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
}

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
import static org.openhab.core.io.transport.modbus.ModbusConstants.MAX_REGISTERS_READ_COUNT;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.openhab.core.thing.binding.generic.ChannelTransformation;
import org.openhab.core.thing.type.ChannelTypeUID;
import org.openhab.core.types.util.UnitUtils;

/**
 * Channel configuration after validation and defaulting.
 *
 * @param properties snapshot of the channel configuration, used to retain unchanged channels during a re-plan
 * @param start protocol address, i.e. the configured address minus {@link DeviceConfig#addressing}
 * @param length number of registers in the first request, or bits for coils and discrete inputs
 * @param runs contiguous requests for a sparse record, empty for an ordinary read
 * @param offsets selected register offsets in output order, empty for a contiguous value
 * @param transform optional read transformation, parsed once at configuration time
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
        int start, int length, List<Run> runs, List<Integer> offsets, @Nullable ChannelTransformation transform,
        DataType type, Swap swap, @Nullable BitField bits, long intervalMs, ErrorPolicy errorPolicy,
        long updateUnchangedIntervalMs, @Nullable Unit<?> unit, WriteMode writeMode, Map<BigDecimal, String> options,
        String commandType, int commandStart, @Nullable BitField commandBits) {

    record Run(int start, int length) {
    }

    private static List<Run> runs(List<Integer> sorted, int addressing, int limit) {
        List<Run> result = new ArrayList<>();
        for (int i = 0; i < sorted.size();) {
            int first = sorted.get(i);
            int length = 1;
            while (length < limit && i + length < sorted.size() && sorted.get(i + length) == first + length) {
                length++;
            }
            result.add(new Run(first - addressing, length));
            i += length;
        }
        return List.copyOf(result);
    }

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
        Configuration parameters = new Configuration(properties);
        // Existing managed Things and numeric YAML addresses can still supply a BigDecimal.
        if (parameters.get("address") instanceof BigDecimal number) {
            parameters.put("address", number.stripTrailingZeros().toPlainString());
        }
        RegisterConfig rc = parameters.as(RegisterConfig.class);
        String address = rc.address;
        if (address == null) {
            throw new IllegalArgumentException("address missing");
        }
        String inputType = rc.inputType.trim().toLowerCase(Locale.ROOT);
        functionCode(inputType);
        DataType type = DataType.parse(rc.dataType);
        List<Integer> addresses = Arrays.stream(address.split(",", -1)).map(String::trim).map(Integer::valueOf)
                .toList();
        int first = addresses.stream().min(Integer::compareTo).orElseThrow();
        int last = addresses.stream().max(Integer::compareTo).orElseThrow();
        if (first < cfg.addressing || last > 65535) {
            throw new IllegalArgumentException("address must be between " + cfg.addressing + " and 65535");
        }
        int start = first - cfg.addressing;
        List<Run> runs = List.of();
        if (rc.skipGaps && (addresses.size() < 2
                || (rc.block != null && !rc.block.isBlank() && !"none".equalsIgnoreCase(rc.block)))) {
            throw new IllegalArgumentException("skipGaps needs an address list without a named block");
        }
        WriteMode writeMode = WriteMode.parse(rc.write);
        List<Integer> offsets = List.of();
        int length;
        if (addresses.size() > 1) {
            if (writeMode != WriteMode.NEVER) {
                throw new IllegalArgumentException("address lists are read-only; set write to never");
            }
            if (BlockPlanner.isBitType(inputType)) {
                throw new IllegalArgumentException("address lists require holding or input registers");
            }
            if (rc.count != null) {
                throw new IllegalArgumentException("an address list replaces count");
            }
            if (type.registers == 1) {
                throw new IllegalArgumentException(rc.dataType + " requires a single address");
            }
            if (type.registers > 1 && addresses.size() != type.registers) {
                throw new IllegalArgumentException(rc.dataType + " requires exactly " + type.registers + " addresses");
            }
            length = last - first + 1;
            if (addresses.size() > MAX_REGISTERS_READ_COUNT) {
                throw new IllegalArgumentException("select at most 125 registers");
            }
            if (rc.skipGaps) {
                List<Integer> sorted = addresses.stream().distinct().sorted().toList();
                runs = runs(sorted, cfg.addressing, Math.clamp(cfg.maxBlockRegisters, 1, MAX_REGISTERS_READ_COUNT));
                length = runs.getFirst().length();
                offsets = addresses.stream().map(sorted::indexOf).toList();
            } else {
                if (length > MAX_REGISTERS_READ_COUNT) {
                    throw new IllegalArgumentException("address list must fit in one read of 125 registers");
                }
                offsets = addresses.stream().map(a -> a - first).toList();
            }
        } else {
            length = BlockPlanner.isBitType(inputType) ? 1 : ValueCodec.registerCount(type, rc.count);
        }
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
        String expression = rc.readTransform;
        ChannelTransformation transform = null;
        if (expression != null && !expression.isBlank()) {
            if (type != DataType.HEX || !ChannelTransformation.isValidTransformation(expression)) {
                throw new IllegalArgumentException("readTransform needs dataType hex and a valid transformation");
            }
            transform = new ChannelTransformation(expression);
        }
        if (type == DataType.HEX) {
            if (BlockPlanner.isBitType(inputType) || writeMode != WriteMode.NEVER
                    || (kind != Kind.STRING && transform == null)) {
                throw new IllegalArgumentException(
                        "hex needs read-only registers and readTransform for non-String channels");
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
        if (rc.writeSettleTime.signum() < 0 || rc.writeSettleTime.compareTo(BigDecimal.valueOf(Long.MAX_VALUE, 3)) > 0
                || rc.writeSettleTime.stripTrailingZeros().scale() > 3) {
            throw new IllegalArgumentException("writeSettleTime must be non-negative with millisecond precision");
        }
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
        return new ChannelInfo(ch.getUID(), kind, properties, rc, inputType, start, length, runs, offsets, transform,
                type, Swap.parse(swap != null && !swap.isBlank() ? swap : cfg.swap), bits,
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

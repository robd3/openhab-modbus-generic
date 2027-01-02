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

import java.math.BigDecimal;
import java.util.Locale;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Configuration of one channel, i.e. one value of the device. Parameter names follow the Home Assistant Modbus
 * integration in camelCase; {@code bit}, {@code bitLength}, {@code write}, {@code verify} and {@code block} are
 * additions.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
public class RegisterConfig {
    /** holding, input, coil or discrete_input. */
    public String inputType = "holding";
    public @Nullable String address;
    /** Channel transformation chain for a read-only hex record. */
    public @Nullable String readTransform;
    /** Read separate contiguous runs of a register list. */
    public boolean skipGaps = false;
    /** Address that commands are written to, if it differs from the one that is read; null means {@link #address}. */
    public @Nullable Integer commandAddress;
    /** auto, holding or coil. */
    public String commandType = "auto";
    /** Lowest bit written in the holding register, independent of the state field. */
    public @Nullable Integer commandBit;
    /** Number of bits written starting at {@link #commandBit}. Null means one. */
    public @Nullable Integer commandBitLength;
    public String dataType = "int16";
    /** Null means the Thing default. */
    public @Nullable String swap;
    public BigDecimal scale = BigDecimal.ONE;
    public BigDecimal offset = BigDecimal.ZERO;
    public @Nullable Integer precision;
    /** Raw values that the device sends for "no value", separated by commas, reported as UNDEF. */
    public @Nullable String nanValue;
    public @Nullable String unit;
    /** Register count of an ASCII or hexadecimal string. */
    public @Nullable Integer count;
    /** Lowest bit of the value that the channel uses, 0 = least significant; null means the whole value. */
    public @Nullable Integer bit;
    /**
     * Weight of each register relative to the next one for {@code uint32} and {@code uint64}, e.g. 1000 if the
     * device splits a counter into MWh and kWh. Null means 65536, a normal binary number.
     */
    public @Nullable Integer registerFactor;
    /** Number of bits starting at {@link #bit}, an unsigned number. */
    public int bitLength = 1;
    /** Raw value written for ON; null means 1. */
    public @Nullable BigDecimal commandOn;
    /** Raw value written for OFF; null means 0. */
    public @Nullable BigDecimal commandOff;
    /**
     * Raw value that is read as ON or OPEN; null means {@link #commandOn}, or everything but 0 without it or with a
     * {@link #commandAddress}.
     */
    public @Nullable BigDecimal stateOn;
    /** Poll interval in seconds, 0 polls only on a refresh command; null means the Thing default. */
    public @Nullable BigDecimal scanInterval;
    public @Nullable String errorPolicy;
    public @Nullable BigDecimal updateUnchangedInterval;
    /** never, always, on-change or only. */
    public String write = "never";
    /**
     * Seconds to suppress repeats of the previous state while a write is pending and again after success. Zero disables
     * settling.
     */
    public BigDecimal writeSettleTime = BigDecimal.ZERO;
    /**
     * Values that a fitting device shows, separated by commas, after {@link #scale} and {@link #offset} and in
     * {@link #unit}; another value is reported in the Thing status. Null means any value.
     */
    public @Nullable String expect;
    /** Report it in the Thing status if the device has no value, see {@link #nanValue}. */
    public boolean expectAvailable = false;
    /**
     * Lowest value that a command may write, after {@link #scale} and {@link #offset} and in
     * {@link #unit}; a command below it is not written. Null means no limit.
     */
    public @Nullable BigDecimal min;
    /** Highest value that a command may write, see {@link #min}. */
    public @Nullable BigDecimal max;
    /**
     * Commands are rounded to a multiple of this value, counted from {@link #min} or 0, in the same units as
     * {@link #min}. Null means no rounding.
     */
    public @Nullable BigDecimal step;
    /**
     * Values with a meaning, e.g. {@code 1=Standby,3=Comfort}, after {@link #scale} and {@link #offset}. The UI
     * shows the labels, the state stays the number. Commands may only write these values. Null means any value.
     */
    public @Nullable String options;
    /** Read the value back after a successful write. */
    public boolean verify = false;
    /** Seconds to wait after a successful write before reading back the state when verify is enabled. */
    public BigDecimal verifyDelay = new BigDecimal("0.5");
    /** A name forces channels into one request, {@code none} forces a request of its own. */
    public @Nullable String block;

    /**
     * Finds the constant for an option of a text parameter, e.g. {@code on-change} for {@code ON_CHANGE}.
     *
     * @throws IllegalArgumentException if there is no such option
     */
    static <E extends Enum<E>> E parseOption(Class<E> type, String parameter, String option) {
        try {
            return Enum.valueOf(type, option.trim().replace('-', '_').toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unknown " + parameter + " " + option, e);
        }
    }
}

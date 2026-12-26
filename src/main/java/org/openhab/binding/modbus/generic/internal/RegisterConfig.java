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
    public @Nullable Integer address;
    public String dataType = "int16";
    /** Null means the Thing default. */
    public @Nullable String swap;
    public BigDecimal scale = BigDecimal.ONE;
    public BigDecimal offset = BigDecimal.ZERO;
    public @Nullable Integer precision;
    /** Raw value that the device sends for "no value", reported as UNDEF. */
    public @Nullable String nanValue;
    public @Nullable String unitOfMeasurement;
    /** Register count of a string. */
    public @Nullable Integer count;
    /** Lowest bit of the value that the channel uses, 0 = least significant; null means the whole value. */
    public @Nullable Integer bit;
    /** Number of bits starting at {@link #bit}, an unsigned number. */
    public int bitLength = 1;
    /** Raw value written for ON; null means 1. */
    public @Nullable BigDecimal commandOn;
    /** Raw value written for OFF; null means 0. */
    public @Nullable BigDecimal commandOff;
    /** Raw value that is read as ON or OPEN; null means {@link #commandOn}, or everything but 0 without it. */
    public @Nullable BigDecimal stateOn;
    /** Poll interval in seconds, 0 polls only on a refresh command; null means the Thing default. */
    public @Nullable BigDecimal scanInterval;
    /** never, always, on-change or only. */
    public String write = "never";
    /**
     * Values that a fitting device shows, separated by commas, after {@link #scale} and {@link #offset} and in
     * {@link #unitOfMeasurement}; another value is reported in the Thing status. Null means any value.
     */
    public @Nullable String expect;
    /** Report it in the Thing status if the device has no value, see {@link #nanValue}. */
    public boolean expectAvailable = false;
    /** Read the value back after a successful write. */
    public boolean verify = false;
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

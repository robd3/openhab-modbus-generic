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

import java.math.BigDecimal;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.modbus.generic.internal.ValueCodec.DataType;
import org.openhab.binding.modbus.generic.internal.ValueCodec.Swap;

/**
 * Tests decoding, scaling and encoding of register values.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
class ValueCodecTest {
    private static byte[] regs(int... r) {
        byte[] b = new byte[r.length * 2];
        for (int i = 0; i < r.length; i++) {
            b[2 * i] = (byte) (r[i] >> 8);
            b[2 * i + 1] = (byte) r[i];
        }
        return b;
    }

    @Test
    void int16ScaledWithNan() {
        assertEquals(new BigDecimal("22.5"), ValueCodec.scale(ValueCodec.decodeRaw(regs(0x00E1), DataType.INT16),
                new BigDecimal("0.1"), BigDecimal.ZERO, null));
        assertEquals(ValueCodec.parseNan("0x8000", 2), ValueCodec.rawUnsigned(regs(0x8000)));
        assertEquals(ValueCodec.parseNan("-32768", 2), ValueCodec.rawUnsigned(regs(0x8000)));
        assertEquals(new BigDecimal("-1"), ValueCodec.decodeRaw(regs(0xFFFF), DataType.INT16));
        assertEquals(new BigDecimal("65535"), ValueCodec.decodeRaw(regs(0xFFFF), DataType.UINT16));
    }

    @Test
    void int32AndSwaps() {
        assertEquals(new BigDecimal("-1000"), ValueCodec.decodeRaw(regs(0xFFFF, 0xFC18), DataType.INT32));
        assertEquals(new BigDecimal("-1000"),
                ValueCodec.decodeRaw(ValueCodec.applySwap(regs(0xFC18, 0xFFFF), Swap.WORD), DataType.INT32));
        assertArrayEquals(regs(0x3412), ValueCodec.applySwap(regs(0x1234), Swap.BYTE));
        assertArrayEquals(regs(0x7856, 0x3412), ValueCodec.applySwap(regs(0x1234, 0x5678), Swap.WORD_BYTE));
    }

    @Test
    void floatAndString() {
        assertEquals(1.5f, ValueCodec.decodeRaw(regs(0x3FC0, 0x0000), DataType.FLOAT32).floatValue());
        assertThrows(ArithmeticException.class, () -> ValueCodec.decodeRaw(regs(0x7FC0, 0), DataType.FLOAT32));
        assertEquals("MST", ValueCodec.decodeString(regs(0x4D53, 0x5400, 0x0000)));
    }

    @Test
    void encodeRoundTrip() {
        BigDecimal raw = ValueCodec.unscale(new BigDecimal("-250"), BigDecimal.ONE, BigDecimal.ZERO);
        assertArrayEquals(new int[] { 0xFFFF, 0xFF06 },
                ValueCodec.toRegisters(ValueCodec.encodeRaw(raw, DataType.INT32)));
        BigDecimal raw2 = ValueCodec.unscale(new BigDecimal("45.5"), new BigDecimal("0.1"), BigDecimal.ZERO);
        assertArrayEquals(new int[] { 455 }, ValueCodec.toRegisters(ValueCodec.encodeRaw(raw2, DataType.UINT16)));
        assertThrows(IllegalArgumentException.class,
                () -> ValueCodec.encodeRaw(new BigDecimal("70000"), DataType.UINT16));
        assertThrows(IllegalArgumentException.class, () -> ValueCodec.encodeRaw(new BigDecimal("300"), DataType.UINT8));
        assertArrayEquals(new int[] { 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF },
                ValueCodec.toRegisters(ValueCodec.encodeRaw(new BigDecimal("18446744073709551615"), DataType.UINT64)));
        assertThrows(IllegalArgumentException.class, () -> ValueCodec.encodeRaw(new BigDecimal("-1"), DataType.UINT64));
    }

    @Test
    void stringStopsAtFirstNul() {
        byte[] b = { 'V', 'N', 'S', 'E', '3', '-', '0', 0, 6, 7 };
        assertEquals("VNSE3-0", ValueCodec.decodeString(b));
    }
}

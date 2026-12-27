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

import java.util.List;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Block;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Mode;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Spec;

/**
 * Tests how channels are merged into read requests.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
class BlockPlannerTest {
    private static Spec s(String id, int start, int len) {
        return new Spec(id, "holding", start, len, 30_000, null);
    }

    @Test
    void mergesContiguousAndRespectsGap() {
        List<Spec> specs = List.of(s("a", 100, 1), s("b", 101, 2), s("c", 105, 1));
        List<Block> b0 = BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of());
        assertEquals(2, b0.size());
        assertEquals(100, b0.get(0).start());
        assertEquals(3, b0.get(0).length());
        List<Block> b2 = BlockPlanner.plan(specs, Mode.AUTO, 120, 2, Set.of());
        assertEquals(1, b2.size());
        assertEquals(6, b2.get(0).length());
        assertEquals("block1", b2.get(0).name());
    }

    @Test
    void respectsMaxLengthIntervalAndTable() {
        List<Spec> specs = List.of(s("a", 0, 2), s("b", 2, 2), new Spec("c", "holding", 4, 1, 60_000, null),
                new Spec("d", "input", 5, 1, 30_000, null));
        // a | b (length 3 exceeded) | c (other interval) | d (other table)
        assertEquals(4, BlockPlanner.plan(specs, Mode.AUTO, 3, 0, Set.of()).size());
    }

    @Test
    void namedNoneAndSplitPoints() {
        List<Spec> specs = List.of(new Spec("a", "holding", 10, 1, 30_000, "x"),
                new Spec("b", "holding", 20, 1, 30_000, "x"), new Spec("c", "holding", 11, 1, 30_000, "none"),
                s("d", 12, 1), s("e", 13, 1));
        List<Block> b = BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of());
        Block x = b.stream().filter(bl -> bl.name().equals("x")).findFirst().orElseThrow();
        assertEquals(11, x.length());
        assertEquals(3, b.size()); // x, c alone, d+e
        assertEquals(4, BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of("holding:13")).size());
        assertEquals("holding:13", BlockPlanner.splitPointFor(
                BlockPlanner.plan(List.of(s("d", 12, 1), s("e", 13, 1)), Mode.AUTO, 120, 0, Set.of()).get(0)));
    }

    @Test
    void automaticNamesSkipConfiguredOnes() {
        List<Spec> specs = List.of(new Spec("a", "holding", 0, 1, 30_000, "block1"), s("b", 10, 1));
        assertEquals(List.of("block1", "block2"),
                BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of()).stream().map(Block::name).toList());
    }

    @Test
    void keepsLearnedBoundaryWhenTheChannelAtTheSplitIsUnlinked() {
        List<Spec> specs = List.of(s("first", 10, 2), s("last", 14, 2));
        List<Block> blocks = BlockPlanner.plan(specs, Mode.AUTO, 120, 2, Set.of("holding:13"));
        assertEquals(List.of(10, 14), blocks.stream().map(Block::start).toList());
        assertEquals(List.of(2, 2), blocks.stream().map(Block::length).toList());
        assertEquals(1, BlockPlanner.plan(specs, Mode.AUTO, 120, 2, Set.of("input:13")).size());
    }

    @Test
    void aSplitCannotCutOneMultiRegisterValue() {
        List<Spec> specs = List.of(s("long", 10, 4), s("next", 14, 2));
        List<Block> blocks = BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of("holding:12"));
        assertEquals(List.of(4, 2), blocks.stream().map(Block::length).toList());
    }

    @Test
    void channelsAtASplitPointStayTogether() {
        List<Spec> specs = List.of(s("a", 3520, 1), s("b", 3520, 1), s("c", 3521, 1), s("d", 3521, 1));
        List<Block> b = BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of("holding:3521"));
        assertEquals(List.of(List.of("a", "b"), List.of("c", "d")),
                b.stream().map(bl -> bl.specs().stream().map(Spec::id).toList()).toList());
    }

    @Test
    void splitPointIsNeverTheStartOfTheBlock() {
        List<Spec> specs = List.of(s("a", 3520, 1), s("b", 3520, 1), s("c", 3521, 1));
        Block block = BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of()).getFirst();
        assertEquals("holding:3521", BlockPlanner.splitPointFor(block));
        Block sameAddress = BlockPlanner.plan(List.of(s("a", 3520, 1), s("b", 3520, 1)), Mode.AUTO, 120, 0, Set.of())
                .getFirst();
        assertNull(BlockPlanner.splitPointFor(sameAddress));
    }

    @Test
    void namedBlockIsCutWhereARequestIsFull() {
        List<Spec> specs = List.of(new Spec("a", "holding", 0, 1, 30_000, "x"),
                new Spec("b", "holding", 123, 2, 30_000, "x"), new Spec("c", "holding", 125, 1, 30_000, "x"));
        List<Block> b = BlockPlanner.plan(specs, Mode.AUTO, 10, 0, Set.of());
        assertEquals(List.of(125, 1), b.stream().map(Block::length).toList());
        assertEquals(List.of("x", "x"), b.stream().map(Block::name).toList());
    }

    @Test
    void namedBlockIsNotSplitOnErrors() {
        List<Spec> specs = List.of(new Spec("a", "holding", 0, 1, 30_000, "x"),
                new Spec("b", "holding", 1, 1, 30_000, "x"));
        assertNull(BlockPlanner.splitPointFor(BlockPlanner.plan(specs, Mode.AUTO, 120, 0, Set.of()).getFirst()));
    }

    @Test
    void bitTablesHoldSixteenTimesAsMany() {
        List<Spec> specs = List.of(new Spec("a", "coil", 0, 1, 30_000, null),
                new Spec("b", "coil", 1999, 1, 30_000, null), new Spec("c", "coil", 2000, 1, 30_000, null));
        assertEquals(2, BlockPlanner.plan(specs, Mode.AUTO, 125, 5000, Set.of()).size());
    }

    @Test
    void offModeReadsSingles() {
        assertEquals(2, BlockPlanner.plan(List.of(s("a", 1, 1), s("b", 2, 1)), Mode.OFF, 120, 0, Set.of()).size());
    }
}

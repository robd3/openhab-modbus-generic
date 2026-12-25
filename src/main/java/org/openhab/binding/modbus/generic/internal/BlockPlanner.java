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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Derives the read requests ("blocks") from the channels.
 * <ol>
 * <li>Channels with a {@code block} name are always read together, one request per name.</li>
 * <li>All other channels are grouped by register table and poll interval and sorted by address.</li>
 * <li>Neighbours are merged while the gap between them is at most {@code maxGap} registers and the request stays
 * within {@code maxBlockRegisters}. A multi-register value is never cut.</li>
 * <li>No merge happens across a learned split point, across a channel with {@code block: none}, or at all in the
 * modes {@code manual} and {@code off}.</li>
 * </ol>
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
final class BlockPlanner {

    enum Mode {
        AUTO,
        MANUAL,
        OFF
    }

    /**
     * A linked channel as seen by the planner.
     *
     * @param length number of registers, or bits for coils and discrete inputs
     * @param block configured block name, {@code none}, or null
     */
    record Spec(String id, String inputType, int start, int length, long intervalMs, @Nullable String block) {
        int end() {
            return start + length;
        }
    }

    /** A planned read request. */
    record Block(String name, String inputType, int start, int length, long intervalMs, List<Spec> specs) {
        @Override
        public String toString() {
            return name + "=" + inputType + " " + start + "+" + length + " @" + (intervalMs / 1000) + "s "
                    + specs.stream().map(Spec::id).toList();
        }
    }

    private static final String AUTO_BLOCK_PREFIX = "block";
    private static final String NO_BLOCK = "none";

    private BlockPlanner() {
    }

    /** A split point {@code holding:32104} prevents merging the value at 32104 with the values before it. */
    static String splitKey(String inputType, int address) {
        return inputType + ":" + address;
    }

    /**
     * @param maxBlockRegisters maximum registers per request; for bit tables this is multiplied by 16
     * @param splitPoints learned split points, see {@link #splitKey}
     * @return the requests, named blocks first
     */
    static List<Block> plan(List<Spec> specs, Mode mode, int maxBlockRegisters, int maxGap, Set<String> splitPoints) {
        int limitRegs = Math.max(1, maxBlockRegisters);
        List<Block> result = new ArrayList<>();
        int autoCounter = 1;

        Map<String, List<Spec>> named = new LinkedHashMap<>();
        Map<String, List<Spec>> groups = new LinkedHashMap<>();
        for (Spec s : specs) {
            String block = s.block();
            if (block != null && !block.isBlank() && !NO_BLOCK.equalsIgnoreCase(block)) {
                named.computeIfAbsent(block + "|" + s.inputType() + "|" + s.intervalMs(), k -> new ArrayList<>())
                        .add(s);
            } else {
                groups.computeIfAbsent(s.inputType() + "|" + s.intervalMs(), k -> new ArrayList<>()).add(s);
            }
        }
        for (List<Spec> group : named.values()) {
            group.sort(Comparator.comparingInt(Spec::start));
            Spec first = group.getFirst();
            int end = group.stream().mapToInt(Spec::end).max().orElse(first.start() + 1);
            result.add(new Block(String.valueOf(first.block()), first.inputType(), first.start(), end - first.start(),
                    first.intervalMs(), List.copyOf(group)));
        }

        for (List<Spec> group : groups.values()) {
            group.sort(Comparator.comparingInt(Spec::start).thenComparing(Spec::id));
            int limit = isBitType(group.getFirst().inputType()) ? limitRegs * 16 : limitRegs;
            List<Spec> current = new ArrayList<>();
            int curStart = 0;
            int curEnd = 0;
            for (Spec s : group) {
                boolean canMerge = !current.isEmpty() && !isSingle(s, mode) && !isSingle(current.getFirst(), mode)
                        && s.start() - curEnd <= maxGap && Math.max(curEnd, s.end()) - curStart <= limit
                        && !splitPoints.contains(splitKey(s.inputType(), s.start()));
                if (canMerge) {
                    current.add(s);
                    curEnd = Math.max(curEnd, s.end());
                } else {
                    if (!current.isEmpty()) {
                        result.add(autoBlock(autoCounter++, current, curStart, curEnd));
                    }
                    current = new ArrayList<>(List.of(s));
                    curStart = s.start();
                    curEnd = s.end();
                }
            }
            if (!current.isEmpty()) {
                result.add(autoBlock(autoCounter++, current, curStart, curEnd));
            }
        }
        return result;
    }

    private static boolean isSingle(Spec s, Mode mode) {
        return mode != Mode.AUTO || NO_BLOCK.equalsIgnoreCase(s.block());
    }

    private static Block autoBlock(int number, List<Spec> specs, int start, int end) {
        Spec first = specs.getFirst();
        return new Block(AUTO_BLOCK_PREFIX + number, first.inputType(), start, end - start, first.intervalMs(),
                List.copyOf(specs));
    }

    static boolean isBitType(String inputType) {
        return "coil".equals(inputType) || "discrete_input".equals(inputType);
    }

    /**
     * Chooses where to split a block that the device rejected: in the middle of its channels, so that repeated
     * failures isolate the faulty range by bisection.
     *
     * @return the split key, or null if the block has only one channel
     */
    static @Nullable String splitPointFor(Block block) {
        if (block.specs().size() < 2) {
            return null;
        }
        List<Spec> sorted = new ArrayList<>(block.specs());
        sorted.sort(Comparator.comparingInt(Spec::start));
        Spec mid = sorted.get(sorted.size() / 2);
        return splitKey(mid.inputType(), mid.start());
    }
}

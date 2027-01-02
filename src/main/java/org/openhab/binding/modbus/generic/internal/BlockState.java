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

import static org.openhab.binding.modbus.generic.internal.GenericBindingConstants.*;

import java.util.concurrent.ScheduledFuture;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.modbus.generic.internal.BlockPlanner.Block;

/**
 * Poll statistics of a block; updated from Modbus callback threads.
 *
 * @author Robert Danzmayr - Initial contribution
 */
@NonNullByDefault
final class BlockState {
    /** Consecutive failures after which a block counts as not responding. */
    static final int FAILURES_BEFORE_SPLIT = 3;

    /** Replaced on replan only to reflect a different automatic name. */
    volatile Block block;
    /** The fixed-rate schedule of this block's polls. */
    @Nullable
    ScheduledFuture<?> poll;
    int consecutiveFailures;
    /** The device answered the last request with "illegal data address". */
    boolean rejected;
    /** Successful reads of the whole Thing when the current series of failures began. */
    long readsAtFirstFailure;
    long ok;
    long failed;
    String lastError = "";
    /** The Thing went OFFLINE since this block was last read. */
    boolean stale;

    BlockState(Block block) {
        this.block = block;
    }

    synchronized void success() {
        consecutiveFailures = 0;
        rejected = false;
        stale = false;
        ok++;
    }

    synchronized void markStale() {
        stale = true;
    }

    synchronized boolean isStale() {
        return stale;
    }

    synchronized int failure(boolean illegalAddress, String error, long totalReads) {
        failed++;
        rejected = illegalAddress;
        if (!illegalAddress) {
            if (consecutiveFailures == 0) {
                readsAtFirstFailure = totalReads;
            }
            consecutiveFailures++;
        }
        lastError = error;
        return consecutiveFailures;
    }

    /** Whether another block was read since this one started to fail, i.e. the device itself is reachable. */
    synchronized boolean othersAnswered(long totalReads) {
        return totalReads > readsAtFirstFailure;
    }

    synchronized boolean hasAnswered() {
        return ok > 0;
    }

    synchronized boolean isFailing() {
        return rejected || consecutiveFailures >= FAILURES_BEFORE_SPLIT;
    }

    synchronized @Nullable String errorSummary() {
        return failed == 0 ? null : block.name() + " " + failed + "/" + (ok + failed) + " " + lastError;
    }
}

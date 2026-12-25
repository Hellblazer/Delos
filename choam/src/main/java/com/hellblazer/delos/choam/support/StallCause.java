/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

/**
 * Root cause classification for CHOAM consensus stalls.
 * <p>
 * When the block consumer detects a stall (consecutive empty polls),
 * {@link StallDiagnostics} analyzes available signals to classify the
 * root cause into one of three categories, each requiring a different
 * recovery strategy.
 * </p>
 *
 * <h2>Diagnostic Thresholds</h2>
 * <p>
 * Causes are determined by analyzing multiple signals over time windows:
 * </p>
 * <ul>
 *   <li><b>PARTITION</b>: some member has &gt; 3 consecutive failures, and no more members than can be faulty have been
 *   reached during the stall, or in the last 30s of it</li>
 *   <li><b>CONSENSUS_SLOW</b>: neither of the others</li>
 *   <li><b>BYZANTINE</b>: signatureFailureRate &gt; 5% OR timingAnomalyRate &gt; 10% (5 minute window). Nothing records
 *   these rates yet, so this is never the diagnosis</li>
 * </ul>
 *
 * <h2>Recovery Strategies</h2>
 * A node that has state asks for the blocks it missed, whatever the cause: see {@link MissedBlocks}. The strategies are
 * for a node without state. There is nothing to synchronize it from until it hears of a block, so they only log that the
 * stall is unresolved.
 * <ul>
 *   <li><b>PARTITION</b> → {@link StallRecoveryStrategy.ReconnectRecovery}</li>
 *   <li><b>CONSENSUS_SLOW</b> → {@link StallRecoveryStrategy.ResyncRecovery}</li>
 *   <li><b>BYZANTINE</b> → {@link StallRecoveryStrategy.ViewChangeRecovery}</li>
 * </ul>
 *
 * @see StallDiagnostics
 * @see StallRecoveryStrategy
 * @author hal.hildebrand
 */
public enum StallCause {
    /**
     * Gossip reaches no more members than can be faulty. This node, or it and a few others, are cut off.
     */
    PARTITION,

    /**
     * No other cause was found. The node reaches enough members, and a block is due that does not arrive: consensus is
     * slow or has stopped, or this node has missed a block.
     */
    CONSENSUS_SLOW,

    /**
     * Byzantine behavior detected - signature failures or timing anomalies.
     * <p>
     * <b>Signals</b>:
     * <ul>
     *   <li>Signature failure rate &gt; 5% (5 minute window), OR</li>
     *   <li>Timing anomaly rate &gt; 10% (5 minute window)</li>
     *   <li>Byzantine violations from {@link ByzantineDetectionMapper}</li>
     *   <li>Equivocation or state corruption detected</li>
     * </ul>
     * <p>
     * <b>Recovery</b>: {@link StallRecoveryStrategy.ViewChangeRecovery}
     * <ul>
     *   <li>Force view change to exclude Byzantine node</li>
     *   <li>Reconfigure committee without malicious member</li>
     *   <li>Log Byzantine incident for forensic analysis</li>
     * </ul>
     */
    BYZANTINE
}

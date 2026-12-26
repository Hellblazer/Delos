/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.processing.ReceivedSignatures;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/**
 * Anybody can bring a validation, and a replica often holds an event but not the log of the event's validator, which is
 * placed elsewhere. Its own log then can't tell a false validation from the one it has, see {@link ReceivedSignatures}.
 * So before a validation takes the place of another, the key state of its validator is read from the group. Only a
 * conflict costs a read.
 * <p>
 * The read is not made where the validation arrives. That can be the one thread which the reads of this member depend
 * on, as when it is among the replicas it writes to itself.
 *
 * @author hal.hildebrand
 */
class ValidationConflicts {
    /** The conflicts being settled at any time. One past that is left as it is: whoever has the good one brings it again */
    static final         int    LIMIT = 16;
    private static final Logger log   = LoggerFactory.getLogger(ValidationConflicts.class);

    private final Executor        executor;
    private final KERL            group;
    private final KERL.AppendKERL local;
    private final Semaphore       permits = new Semaphore(LIMIT);

    /**
     * @param local    the log of this replica
     * @param group    reads from the replicas that hold an identifier
     * @param executor runs what waits for such a read
     */
    ValidationConflicts(KERL.AppendKERL local, KERL group, Executor executor) {
        this.local = local;
        this.group = group;
        this.executor = executor;
    }

    /**
     * @return the validations to append now. The others are in conflict with a stored one, and replace it later if they
     * are better
     */
    Validations settle(Validations offered) {
        return settle(EventCoordinates.from(offered.getCoordinates()), offered);
    }

    private Validations settle(EventCoordinates coordinates, Validations offered) {
        var stored = local.getValidations(coordinates);
        if (stored == null) {
            // the read failed, so there may be some to replace
            return offered.toBuilder().clearValidations().build();
        }
        if (stored.isEmpty()) {
            return offered;
        }
        var event = local.getKeyEvent(coordinates);
        if (event == null) {
            // there is nothing to verify any of them with, until the event is here
            return offered;
        }
        var now = offered.getValidationsList().stream().filter(v -> {
            var validator = EventCoordinates.from(v.getValidator());
            var signature = JohnHancock.from(v.getSignature());
            var other = stored.get(validator);
            if (other == null || local.getKeyState(validator) != null) {
                // nothing to replace, or the log can tell for itself
                return true;
            }
            if (!other.equals(signature)) {
                settle(event, validator, signature);
            }
            // also if it is the stored one, which may have given way by the time that this is appended
            return false;
        }).toList();
        return now.size() == offered.getValidationsCount() ? offered : offered.toBuilder()
                                                                              .clearValidations()
                                                                              .addAllValidations(now)
                                                                              .build();
    }

    /**
     * The same for what a peer sends when it reconciles. The validations are stored for the event they come with, so that
     * is the one to look at, whatever event they say they are for
     */
    List<KeyEventWithAttachmentAndValidations_> settle(List<KeyEventWithAttachmentAndValidations_> items) {
        return items.stream().map(item -> {
            if (item.getValidations().getValidationsCount() == 0) {
                return item;
            }
            EventCoordinates coordinates;
            try {
                coordinates = ProtobufEventFactory.from(item.getEvent()).getCoordinates();
            } catch (RuntimeException e) {
                log.debug("Without its validations: an event that cannot be read", e);
                return item.toBuilder().clearValidations().build();
            }
            return item.toBuilder().setValidations(settle(coordinates, item.getValidations())).build();
        }).toList();
    }

    private void settle(KeyEvent event, EventCoordinates validator, JohnHancock offered) {
        if (!permits.tryAcquire()) {
            log.debug("Too many conflicts, leaving the validation of: {} by: {}", event.getCoordinates(), validator);
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    var state = group.getKeyState(validator);
                    if (state != null) {
                        replace(event, validator, state, offered);
                    }
                } catch (RuntimeException e) {
                    log.debug("Not settled: the validation of: {} by: {}", event.getCoordinates(), validator, e);
                } finally {
                    permits.release();
                }
            });
        } catch (RejectedExecutionException e) {
            // this member is stopping
            permits.release();
        }
    }

    /** One at a time, and with what is stored now: another may have been settled since this one came */
    private synchronized void replace(KeyEvent event, EventCoordinates validator, KeyState state, JohnHancock offered) {
        var validations = local.getValidations(event.getCoordinates());
        var stored = validations == null ? null : validations.get(validator);
        if (stored != null && ReceivedSignatures.replaces(state, event, stored, offered)) {
            local.appendValidations(event.getCoordinates(), Map.of(validator, offered));
        }
    }
}

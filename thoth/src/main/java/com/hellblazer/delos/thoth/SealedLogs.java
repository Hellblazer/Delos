/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.DelegatedEstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * What counts of the logs of delegated identifiers. The log of a delegator has replicas of its own, so a replica of the
 * delegate has to ask them for the seals. It does so before it opens its own log for the append: {@link #prepare}. The
 * append then goes by what was read, and an event without a seal comes again.
 * <p>
 * A seal can go, when a rotation of the delegator takes out the interactions of whoever had its key. So whoever reads
 * the log of a delegate looks for the seals once more: {@link #counted}.
 *
 * @author hal.hildebrand
 */
final class SealedLogs implements Delegations {
    /** The delegators that are asked for at once, at most. The events of others come again */
    static final int MAX_DELEGATORS = 16;
    /** A delegator can be delegated itself. Longer chains than this are not followed, and their events do not count */
    static final int MAX_DEPTH      = 4;
    /** The delegators whose seals are kept from {@link #prepare} to the append, at most */
    static final int MAX_KEPT       = 256;

    private static final Logger log = LoggerFactory.getLogger(SealedLogs.class);

    private final Executor                             executor;
    private final Logs                                 logs;
    private final Map<Identifier, Map<Sealed, Place>> kept = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Identifier, Map<Sealed, Place>> eldest) {
            return size() > MAX_KEPT;
        }
    };

    /** @param executor - for the questions about several delegators, which wait for the answers */
    SealedLogs(Logs logs, Executor executor) {
        this.logs = logs;
        this.executor = executor;
    }

    /**
     * Read the seals that these events need before they can be appended. This asks other members, so no lock and no
     * connection is to be held.
     *
     * @param kerl - the log that they are to be appended to
     */
    void prepare(Collection<KeyEvent> events, KERL kerl, Duration limit) {
        var inceptions = new HashMap<Identifier, Identifier>();
        var delegators = new LinkedHashSet<Identifier>();
        for (var event : events) {
            if (event instanceof DelegatedInceptionEvent inception) {
                inceptions.put(event.getIdentifier(), inception.getDelegatingPrefix());
            }
            if (event instanceof DelegatedEstablishmentEvent && !isCurrent(event, kerl)) {
                var delegator = inceptions.computeIfAbsent(event.getIdentifier(), id -> delegatorOf(id, kerl));
                if (delegator != null) {
                    delegators.add(delegator);
                }
            }
        }
        if (delegators.isEmpty()) {
            return;
        }
        var deadline = Instant.now().plus(limit);
        var reads = delegators.stream()
                              .limit(MAX_DELEGATORS)
                              .map(d -> CompletableFuture.runAsync(() -> keep(d, deadline), executor))
                              .toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(reads).get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.debug("Not all seals were read: {}", e.toString());
        }
    }

    private void keep(Identifier delegator, Instant deadline) {
        var seals = Optional.<Map<Sealed, Place>>empty();
        try {
            seals = seals(delegator, deadline, 1);
        } finally {
            synchronized (kept) {
                // Not the ones that were read before: they can be gone
                kept.remove(delegator);
                seals.ifPresent(s -> kept.put(delegator, s));
            }
        }
    }

    @Override
    public Optional<Place> seal(KERL kerl, Identifier delegator, KeyEvent event) {
        synchronized (kept) {
            return Optional.ofNullable(kept.getOrDefault(delegator, Map.of()).get(sealed(event, kerl)));
        }
    }

    /**
     * @return the log up to the first inception or rotation that its delegator has not sealed, or empty if that cannot be
     * told now
     */
    Optional<KeyLogs.Log> counted(KeyLogs.Log all, Instant deadline) {
        return counted(all, deadline, 0);
    }

    private Optional<KeyLogs.Log> counted(KeyLogs.Log all, Instant deadline, int depth) {
        if (all.keyEvents().stream().noneMatch(DelegatedEstablishmentEvent.class::isInstance)) {
            return Optional.of(all);
        }
        if (depth == MAX_DEPTH) {
            return Optional.of(all.first(0));
        }
        var delegator = ((DelegatedInceptionEvent) all.keyEvents().getFirst()).getDelegatingPrefix();
        return seals(delegator, deadline, depth + 1).map(seals -> {
            for (int i = 0; i < all.keyEvents().size(); i++) {
                var event = all.keyEvents().get(i);
                if (event instanceof DelegatedEstablishmentEvent && !seals.containsKey(
                new Sealed(event.getIdentifier(), all.events().get(i), event.getSequenceNumber()))) {
                    log.info("No seal of: {} for: {}", delegator, event.getCoordinates());
                    return all.first(i);
                }
            }
            return all;
        });
    }

    /** @return where the seals of the delegator are, or empty if its log cannot be read now */
    private Optional<Map<Sealed, Place>> seals(Identifier delegator, Instant deadline, int depth) {
        return logs.read(delegator, deadline).flatMap(l -> counted(l, deadline, depth)).map(counted -> {
            var seals = new HashMap<Sealed, Place>();
            for (var event : counted.keyEvents()) {
                var in = switch (event) {
                    case InteractionEvent interaction -> interaction.getSeals();
                    case RotationEvent rotation -> rotation.getSeals();
                    default -> List.<Seal>of();
                };
                // The last event with the seal counts, and in it the first place, as in SAME_LOG
                for (int i = in.size() - 1; i >= 0; i--) {
                    if (in.get(i) instanceof EventSeal seal) {
                        seals.put(
                        new Sealed(seal.getPrefix(), seal.getDigest(), ULong.valueOf(seal.getSequenceNumber())),
                        new Place(event.getSequenceNumber(), i));
                    }
                }
            }
            return seals;
        });
    }

    private static Identifier delegatorOf(Identifier delegate, KERL kerl) {
        var state = kerl.getKeyState(delegate);
        return state == null || !state.isDelegated() ? null : state.getDelegatingIdentifier().orElse(null);
    }

    /** @return whether the log has the event, and nothing has taken its place */
    static boolean isCurrent(KeyEvent event, KERL kerl) {
        var state = kerl.getKeyState(event.getIdentifier(), event.getSequenceNumber());
        return state != null && state.getDigest().equals(event.hash(kerl.getDigestAlgorithm()));
    }

    private static Sealed sealed(KeyEvent event, KERL kerl) {
        return new Sealed(event.getIdentifier(), event.hash(kerl.getDigestAlgorithm()), event.getSequenceNumber());
    }

    /** Reads the log of an identifier from its replicas */
    @FunctionalInterface
    interface Logs {
        /** @return the log as a majority has it, whether its seals are there or not, or empty if they did not tell */
        Optional<KeyLogs.Log> read(Identifier identifier, Instant deadline);
    }

    /** What a seal names */
    private record Sealed(Identifier identifier, Digest digest, ULong sequenceNumber) {
    }
}

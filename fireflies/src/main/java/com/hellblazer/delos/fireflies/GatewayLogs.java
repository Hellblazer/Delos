/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.proto.Gateway;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * The key logs that the gateways of one round send with the notes of the members. A joining member knows none of them,
 * and one gateway may lie. So it goes by a log if as many gateways have it as have to agree on the view: one of them is
 * honest. A gateway whose log goes on from it has it too. Later keys that too few of them have come by gossip.
 *
 * @author hal.hildebrand
 */
class GatewayLogs {
    private static final Logger log = LoggerFactory.getLogger(GatewayLogs.class);

    private final DigestAlgorithm              algorithm;
    private final int                          majority;
    private final Map<Identifier, List<Log>>   offered = new HashMap<>();
    private final List<Offer>                  offers  = new ArrayList<>();
    private final Map<KERL_, Optional<Log>>    read    = new HashMap<>();
    private final Verifiers                    verifiers;

    /** @param majority - how many gateways have to agree */
    GatewayLogs(Verifiers verifiers, int majority, DigestAlgorithm algorithm) {
        this.verifiers = verifiers;
        this.majority = majority;
        this.algorithm = algorithm;
    }

    /**
     * The logs that a gateway sends. Each is whole, or the joining member would take keys for current that are replaced.
     * One that is too large does not keep out those after it.
     *
     * @param identifiers - the most important first
     * @param max         - of all together, in bytes
     */
    static List<KERL_> of(List<? extends Identifier> identifiers, Verifiers verifiers, int max) {
        var logs = new ArrayList<KERL_>();
        var size = 0;
        for (var id : identifiers) {
            var log = verifiers.eventsAfter(id, null, Integer.MAX_VALUE);
            if (log.getEventsCount() > 0 && size + log.getSerializedSize() <= max) {
                size += log.getSerializedSize();
                logs.add(log);
            }
        }
        return logs;
    }

    /**
     * @param diadem     - of the view that the gateway names
     * @param successors - the notes it sends of those that this member gossips with
     */
    void add(Digest diadem, Gateway gateway, Collection<NoteWrapper> successors) {
        var from = new HashSet<Identifier>();
        for (var kerl : gateway.getKeysList()) {
            read.computeIfAbsent(kerl, k -> read(k, algorithm)).ifPresent(l -> {
                if (from.add(l.identifier)) { // else one gateway would count twice
                    offered.computeIfAbsent(l.identifier, _ -> new ArrayList<>()).add(l);
                }
            });
        }
        offers.add(new Offer(diadem, List.copyOf(successors)));
    }

    /**
     * @return true if as many gateways as have to agree name the view, and send only successors whose notes can be
     * verified. One of them is honest, so its successors are among them, and gossip can start
     */
    boolean agreeOn(Digest diadem) {
        return offers.stream()
                     .filter(o -> o.diadem.equals(diadem))
                     .filter(o -> o.successors.stream().allMatch(this::hasKeys))
                     .count() >= majority;
    }

    /** Take the logs that are agreed on */
    void adopt() {
        offered.keySet().forEach(id -> agreed(id).ifPresent(l -> verifiers.adopt(id, l.events)));
    }

    /** @return whether the note of any successor can be verified, if these are all the answers. Or there is none */
    boolean areOfUse(Digest diadem) {
        var successors = offers.stream()
                               .filter(o -> o.diadem.equals(diadem))
                               .flatMap(o -> o.successors.stream())
                               .toList();
        return successors.isEmpty() || successors.stream().anyMatch(this::hasKeys);
    }

    private Optional<Log> agreed(Identifier identifier) {
        var logs = offered.getOrDefault(identifier, List.of());
        Log furthest = null;
        for (var l : logs) {
            if (logs.stream().filter(l::precedes).count() < majority) {
                continue;
            }
            if (furthest == null || furthest.precedes(l)) {
                furthest = l;
            } else if (!l.precedes(furthest)) {
                log.warn("Gateways have conflicting logs of: {}", identifier);
                return Optional.empty();
            }
        }
        return Optional.ofNullable(furthest);
    }

    private boolean hasKeys(NoteWrapper note) {
        return switch (verifiers.standing(note.getIdentifier(), note.getEstablishment())) {
            case CURRENT, UNCHECKED -> true;
            case REPLACED -> false;
            case LATER, UNKNOWN -> agreed(note.getIdentifier()).filter(
            l -> l.establishments.getLast().equals(note.getEstablishment().digest())).isPresent();
        };
    }

    /** @return the log, if it is that of one identifier, ends with its keys and every event in it is valid */
    static Optional<Log> read(KERL_ events, DigestAlgorithm algorithm) {
        var kerl = new MemKERL(algorithm);
        var establishments = new ArrayList<Digest>();
        Identifier identifier = null;
        try {
            var place = 0;
            var ends = false;
            Digest end = null;
            for (var e : events.getEventsList()) {
                var event = ProtobufEventFactory.from(e).event();
                if (identifier == null) {
                    identifier = event.getIdentifier();
                }
                if (!identifier.equals(event.getIdentifier()) || event.getSequenceNumber().longValue() != place++
                || end != null && !end.equals(event.getPriorEventDigest())) {
                    return Optional.empty();
                }
                kerl.append(event);
                ends = event instanceof EstablishmentEvent;
                end = event.hash(algorithm);
                if (ends) {
                    establishments.add(end);
                }
            }
            if (!ends) {
                return Optional.empty(); // what follows the keys could be made up by the one gateway
            }
        } catch (RuntimeException e) {
            log.warn("Invalid log of: {}", identifier, e);
            return Optional.empty();
        }
        return identifier == null ? Optional.empty() : Optional.of(new Log(identifier, establishments, events));
    }

    /** @param establishments - the hashes of the establishment events. The others do not change the keys */
    record Log(Identifier identifier, List<Digest> establishments, KERL_ events) {
        /** @return true if the other log has the same keys, or goes on from this one */
        boolean precedes(Log other) {
            return establishments.size() <= other.establishments.size() && establishments.equals(
            other.establishments.subList(0, establishments.size()));
        }

        Log withoutEvents() {
            return new Log(identifier, establishments, KERL_.getDefaultInstance());
        }
    }

    private record Offer(Digest diadem, List<NoteWrapper> successors) {
    }
}

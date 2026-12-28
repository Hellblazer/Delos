/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType;
import com.google.protobuf.Message;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.fireflies.ViewManagement.Ballot;
import com.hellblazer.delos.fireflies.proto.SignedViewChange;
import com.hellblazer.delos.fireflies.proto.ViewChange;

import java.util.*;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * What the observers of a view have said on the next one. An attempt at it has two levels: the observers vote, and each
 * that holds a majority of the votes then confirms them by name. The confirmation is of a ballot if all the votes it
 * names are for that one, and of none otherwise. A majority that confirms one ballot in one attempt installs it.
 * <p>
 * A vote of a later attempt names a majority of the confirmations of the attempt before. If one of them is of a ballot,
 * the vote has to be for that. Any two majorities have an honest observer in common, and it confirms once in an attempt,
 * so nobody can be shown a majority without the ballot that was installed.
 * <p>
 * So a message counts only once all that it names is here and counts, and allows it. Until then it waits. Of an observer
 * that says two things on one level the first is kept, and another only if a message that is kept names it, as whoever
 * sent that has counted it. There is always room for what another observer has named, or what that follows from. Else a
 * faulty one could fill the room with other things, and what the others say would never count here.
 */
final class ViewVotes {
    /** Of the id of a run, in bytes. A member makes up its own */
    static final         int MAX_RUN     = 128;
    private static final int MAX_ATTEMPT = Integer.MAX_VALUE / 2 - 1;

    private final IntSupplier                     majority;
    private final IntSupplier                     versions;
    private final Map<Digest, Said>               byName    = new HashMap<>();
    private final Map<Place, List<Said>>          places    = new HashMap<>();
    /** Named by a message that is here, and not here */
    private final Set<Digest>                     wanted    = new HashSet<>();
    /** Not taken, by name, with the digest that the gossip goes by. Else they would be sent again and again */
    private final Map<Place, Map<Digest, Digest>> refused   = new HashMap<>();
    /** The attempts with confirmations that count, and that were not looked at since */
    private final NavigableSet<Integer>           uncounted = new TreeSet<>();
    /** Whether anything has come that was not looked at since */
    private boolean                               arrived;

    /**
     * @param majority - how many observers have to say the same
     * @param versions - how many different things that one observer says on one level are kept at most
     */
    ViewVotes(IntSupplier majority, IntSupplier versions) {
        this.majority = majority;
        this.versions = versions;
    }

    static int levelOf(int attempt, boolean confirms) {
        return 2 * attempt + (confirms ? 1 : 0);
    }

    /** @return the name of the change. The signature is not part of it, as there can be several good ones */
    static Digest nameOf(ViewChange change, DigestAlgorithm algorithm) {
        return algorithm.digest(change.toByteString());
    }

    /** @return whether nothing is in the message but what it is defined to have. The signature does not cover all of it */
    static boolean isPlain(Message message) {
        return message.getUnknownFields().asMap().isEmpty() && message.getAllFields().entrySet().stream().allMatch(e -> {
            if (e.getKey().getJavaType() != JavaType.MESSAGE) {
                return true;
            }
            return e.getKey().isRepeated() ? ((List<?>) e.getValue()).stream().allMatch(m -> isPlain((Message) m))
                                           : isPlain((Message) e.getValue());
        });
    }

    /**
     * @return whether the message would be taken if it is signed. A vote or confirmation follows on a majority of the level
     * before. Without those here it is not taken yet, and comes again by gossip. This bounds the attempts that a faulty
     * observer can vote in.
     */
    synchronized boolean takes(Said said) {
        if (byName.containsKey(said.name)) {
            return false;
        }
        if (!said.isWellFormed(majority.getAsInt()) || said.level > 0 && observersAt(said.level - 1) < majority.getAsInt()) {
            return false;
        }
        var others = places.getOrDefault(said.place(), List.of());
        if (others.isEmpty()) {
            return true;
        }
        if (wanted.contains(said.name) && isVouchedFor(said, others)) {
            return true;
        }
        return wanted.contains(said.name) && others.size() < versions.getAsInt();
    }

    /**
     * @return whether another observer names the message, or names one of the same observer that follows from it. A
     * message that names two of one observer never counts, and is good for the first of them only
     */
    private boolean isVouchedFor(Said said, List<Said> others) {
        return byName.values()
                     .stream()
                     .filter(s -> s.state != State.VOID && s.level == said.level + 1 && s.names.contains(said.name))
                     .filter(s -> others.stream().noneMatch(o -> o != said && s.names.contains(o.name)))
                     .anyMatch(s -> !s.observer.equals(said.observer) || isVouchedFor(s, places.get(s.place())));
    }

    /** @return whether the message is a second one of its observer that is not taken, and that was not noted yet */
    synchronized boolean isAnother(Said said) {
        return !byName.containsKey(said.name) && places.containsKey(said.place()) && said.isWellFormed(majority.getAsInt())
        && !takes(said) && refused.getOrDefault(said.place(), Map.of()).size() < versions.getAsInt()
        && !refused.getOrDefault(said.place(), Map.of()).containsKey(said.name);
    }

    private boolean isNamed(Digest name) {
        return byName.values().stream().anyMatch(s -> s.names.contains(name));
    }

    /** Take the message, of which the signature was verified, or note that it is not to be sent again */
    synchronized boolean add(Said said) {
        if (!takes(said)) {
            if (isAnother(said)) {
                refused.computeIfAbsent(said.place(), _ -> new HashMap<>()).put(said.name, said.hash);
            }
            return false;
        }
        put(said);
        return true;
    }

    /** Take the message if it is not here */
    synchronized void put(Said said) {
        if (byName.containsKey(said.name)) {
            return;
        }
        byName.put(said.name, said);
        arrived = true;
        places.computeIfAbsent(said.place(), _ -> new ArrayList<>()).add(said);
        wanted.remove(said.name);
        for (var name : said.names) {
            if (!byName.containsKey(name)) {
                wanted.add(name);
            }
        }
        // It can be taken now that this one is here
        refused.values().forEach(not -> not.keySet().removeAll(wanted));
        // What waits names only what is of the level before
        byName.values()
              .stream()
              .filter(s -> s.state == State.WAITS && s.level >= said.level)
              .sorted(Said.ORDER)
              .toList()
              .forEach(this::settle);
    }

    private void settle(Said said) {
        var named = said.names.stream().map(byName::get).toList();
        if (named.stream().anyMatch(n -> n != null && (n.state == State.VOID || n.level != said.level - 1))) {
            said.state = State.VOID;
            return;
        }
        if (named.stream().anyMatch(n -> n == null || n.state == State.WAITS)) {
            return;
        }
        if (named.stream().map(n -> n.observer).distinct().count() < named.size()) {
            said.state = State.VOID;
            return;
        }
        if (said.isConfirmation()) {
            var ballots = named.stream().map(n -> n.ballot).distinct().toList();
            said.ballot = ballots.size() == 1 ? ballots.getFirst() : null;
            uncounted.add(said.attempt());
        } else if (!named.stream().map(n -> n.ballot).filter(Objects::nonNull).allMatch(said.ballot::equals)) {
            said.state = State.VOID;
            return;
        }
        said.state = State.COUNTS;
    }

    synchronized void clear() {
        byName.clear();
        places.clear();
        wanted.clear();
        refused.clear();
        uncounted.clear();
        arrived = false;
    }

    synchronized boolean isEmpty() {
        return byName.isEmpty();
    }

    synchronized boolean isCounted() {
        return uncounted.isEmpty();
    }

    /** @return what counts of the level */
    synchronized List<Said> at(int level) {
        return byName.values()
                     .stream()
                     .filter(s -> s.level == level && s.state == State.COUNTS)
                     .sorted(Said.ORDER)
                     .toList();
    }

    /** @return how many observers have said something on the level that counts */
    synchronized int observersAt(int level) {
        return (int) at(level).stream().map(s -> s.observer).distinct().count();
    }

    /** @return whether anything counts of the attempt, or of a later one */
    synchronized boolean hasFrom(int attempt) {
        return byName.values().stream().anyMatch(s -> s.state == State.COUNTS && s.attempt() >= attempt);
    }

    /** @return the last vote of the observer, or null */
    synchronized SignedViewChange lastVoteOf(Digest observer) {
        return byName.values()
                     .stream()
                     .filter(s -> s.observer.equals(observer) && !s.isConfirmation())
                     .max(Comparator.comparingInt(s -> s.level))
                     .map(s -> s.signed)
                     .orElse(null);
    }

    /**
     * Count the confirmations that have come since the last time. One that is behind may find the view that the others have
     * installed in an earlier attempt.
     *
     * @return what installs a view, or null if there is none. It is found again if it is not installed
     */
    synchronized Quorum won() {
        for (var it = uncounted.iterator(); it.hasNext(); ) {
            var won = unanimous(levelOf(it.next(), true));
            if (won != null) {
                return won;
            }
            it.remove();
        }
        return null;
    }

    /** @return whether {@link #won()} would find something. Nothing is counted by this */
    synchronized boolean hasWon() {
        return uncounted.stream().anyMatch(attempt -> unanimous(levelOf(attempt, true)) != null);
    }

    /** @return whether anything has come since this was asked last */
    synchronized boolean takeArrived() {
        final var had = arrived;
        arrived = false;
        return had;
    }

    /** @return a majority of the level that says the same ballot, or null if there is none */
    synchronized Quorum unanimous(int level) {
        return at(level).stream()
                        .filter(s -> s.ballot != null)
                        .collect(Collectors.groupingBy(s -> s.ballot))
                        .entrySet()
                        .stream()
                        .map(e -> quorum(e.getKey(), e.getValue().stream()))
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(null);
    }

    /** @return a majority of the votes of the attempt, or null. The ballot is null if they are not all for one */
    synchronized Quorum votes(int attempt) {
        var level = levelOf(attempt, false);
        var same = unanimous(level);
        return same != null ? same : quorum(null, at(level).stream());
    }

    /** @return a majority of the confirmations of the attempt, or null. With the ballot that one of them is of, if any */
    synchronized Quorum confirmations(int attempt) {
        var all = at(levelOf(attempt, true));
        var ballot = all.stream().map(s -> s.ballot).filter(Objects::nonNull).findFirst().orElse(null);
        return quorum(ballot, Stream.concat(all.stream().filter(s -> s.ballot != null && s.ballot.equals(ballot)),
                                            all.stream().filter(s -> s.ballot == null)));
    }

    private Quorum quorum(Ballot ballot, Stream<Said> of) {
        var one = new LinkedHashMap<Digest, Said>();
        of.forEach(s -> one.putIfAbsent(s.observer, s));
        var size = majority.getAsInt();
        return one.size() < size ? null : new Quorum(ballot, one.values().stream().limit(size).toList());
    }

    /** @return the messages of the quorum and all that they follow from, the first level first */
    synchronized List<Said> proofOf(Quorum quorum) {
        return proofOf(quorum.said);
    }

    /** @return the messages and all that is here that they follow from, the first level first */
    synchronized List<Said> proofOf(Collection<Said> of) {
        var proof = new HashSet<Said>();
        var next = new ArrayDeque<>(of);
        while (!next.isEmpty()) {
            var said = next.pop();
            if (proof.add(said)) {
                said.names.stream().map(byName::get).filter(Objects::nonNull).forEach(next::add);
            }
        }
        return proof.stream().sorted(Said.ORDER).toList();
    }

    /** @return all that others can use, the first level first, as a member takes no other before */
    synchronized List<Said> toPassOn() {
        return byName.values().stream().filter(s -> s.state != State.VOID).sorted(Said.ORDER).toList();
    }

    /** @return the digests of all that is not to be sent here */
    synchronized List<Digest> known() {
        return Stream.concat(byName.values().stream().map(s -> s.hash),
                             refused.values().stream().flatMap(not -> not.values().stream()))
                     .collect(Collectors.toCollection(ArrayList::new));
    }

    enum State {
        /** for something that it names */
        WAITS, COUNTS,
        /** It names what does not allow it */
        VOID
    }

    private record Place(Digest observer, int level) {
    }

    /** As many messages of one level, each of another observer, as make a majority */
    record Quorum(Ballot ballot, List<Said> said) {
        List<Digest> names() {
            return said.stream().map(s -> s.name).toList();
        }
    }

    /** A vote or a confirmation */
    static final class Said {
        private static final Comparator<Said> ORDER = Comparator.<Said>comparingInt(s -> s.level)
                                                                .thenComparing(s -> s.observer)
                                                                .thenComparing(s -> s.name);

        final            Digest           observer;
        final            int              level;
        final            Digest           name;
        final            List<Digest>     names;
        final            SignedViewChange signed;
        final            Digest           hash;
        /** That the vote is for or that the confirmation is of. Null for one of none, or that does not count yet */
        private volatile Ballot           ballot;
        private volatile State            state = State.WAITS;

        /** @throws RuntimeException if it has ids that cannot be read */
        Said(SignedViewChange signed, DigestAlgorithm algorithm) {
            var change = signed.getChange();
            if (change.getAttempt() < 0 || change.getAttempt() > MAX_ATTEMPT) {
                throw new IllegalArgumentException("No such attempt: " + change.getAttempt());
            }
            this.signed = signed;
            observer = Digest.from(change.getObserver());
            level = levelOf(change.getAttempt(), change.getConfirms());
            name = nameOf(change, algorithm);
            hash = algorithm.digest(signed.toByteString());
            names = change.getNamesList().stream().map(Digest::from).toList();
            ballot = change.getConfirms() ? null : Ballot.of(change, algorithm);
        }

        int attempt() {
            return level / 2;
        }

        boolean isConfirmation() {
            return level % 2 == 1;
        }

        SignedViewChange signed() {
            return signed;
        }

        Digest hash() {
            return hash;
        }

        Ballot ballot() {
            return ballot;
        }

        private Place place() {
            return new Place(observer, level);
        }

        private boolean isWellFormed(int majority) {
            var change = signed.getChange();
            return names.size() == (level == 0 ? 0 : majority) && names.stream().distinct().count() == names.size()
            && (isConfirmation() ? change.getJoinsCount() + change.getLeavesCount() + change.getObserversCount() == 0
                                 : change.getObserversCount() > 0 && areInOrder(change.getJoinsList().stream())
                                 && areInOrder(change.getLeavesList().stream())
                                 && areInOrder(change.getObserversList().stream().map(com.hellblazer.delos.fireflies.proto.Observing::getObserver))
                                 && change.getObserversList().stream().allMatch(o -> o.getRun().size() <= MAX_RUN));
        }

        /** Else one ballot could be written in any number of ways */
        private static boolean areInOrder(Stream<Digeste> ids) {
            var all = ids.map(Digest::from).toList();
            return IntStream.range(1, all.size()).allMatch(i -> all.get(i - 1).compareTo(all.get(i)) < 0);
        }
    }
}

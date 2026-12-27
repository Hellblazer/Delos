/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.ConsensusRecords.Finding;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.BlockStore;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.choam.support.StoredChain;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.joou.ULong;

import java.io.File;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * What the block stores of stopped members say, for a person who has to choose the members that a chain goes on with. The
 * chain goes on only with a quorum of the committee of its newest view, each with its block store and the consensus records
 * beside it. Nothing is changed in the files. The store of a running member cannot be read, as the member has it open.
 *
 * @author hal.hildebrand
 */
public final class StoreReport {
    private final DigestAlgorithm digestAlgorithm;
    private final PrintStream     out;
    private final List<File>      unread = new ArrayList<>();

    private StoreReport(DigestAlgorithm digestAlgorithm, PrintStream out) {
        this.digestAlgorithm = digestAlgorithm;
        this.out = out;
    }

    /**
     * Ends with 0 if the stores have the seats of a quorum, and all could be read
     *
     * @param args - the files of the block stores, of all members that can be reached
     */
    public static void main(String[] args) {
        if (args.length == 0) {
            System.err.println("Usage: StoreReport <block store>...");
            System.exit(2);
        }
        System.exit(report(Arrays.stream(args).map(File::new).toList(), DigestAlgorithm.DEFAULT, System.out) ? 0 : 1);
    }

    /**
     * Print what the stores say
     *
     * @return whether all could be read, are of one chain, and have the seats of a quorum of the newest committee
     */
    public static boolean report(List<File> stores, DigestAlgorithm digestAlgorithm, PrintStream out) {
        return new StoreReport(digestAlgorithm, out).report(stores);
    }

    private static Reconfigure committeeOf(HashedCertifiedBlock view) {
        return view.block.hasGenesis() ? view.block.getGenesis().getInitialView() : view.block.getReconfigure();
    }

    private static List<Digest> seatsOf(HashedCertifiedBlock view) {
        return committeeOf(view).getJoinsList().stream().map(j -> Digest.from(j.getMember().getVm().getId())).toList();
    }

    /** @return the block that has the committee which certified the block, or null if the store does not have it */
    private static HashedCertifiedBlock viewOf(HashedCertifiedBlock block, BlockStore store, DigestAlgorithm algorithm) {
        if (block.block.hasGenesis()) {
            return block;
        }
        var view = store.getCertifiedBlock(ULong.valueOf(block.block.getHeader().getLastReconfig()));
        return view == null ? null : new HashedCertifiedBlock(algorithm, view);
    }

    private boolean report(List<File> stores) {
        var chains = stores.stream().map(this::read).filter(c -> c != null).toList();
        var newest = chains.stream()
                           .max(Comparator.comparing(c -> c.view.height()))
                           .map(c -> c.view)
                           .orElse(null);
        if (newest == null) {
            out.println("No store has a committee.");
            return false;
        }
        var one = isOneChain(chains);
        var seats = seatsOf(newest);
        var needed = Committee.quorumOf(seats.size());
        out.printf("%nThe newest committee is of block: %s hash: %s, seats: %s needed: %s%n", newest.height(), newest.hash,
                   seats.size(), needed);
        var held = new TreeSet<Digest>();
        var twice = false;
        for (var chain : chains) {
            if (chain.without != null) {
                out.printf("  %s: no seat, %s%n", chain.file, chain.without);
                continue;
            }
            Finding found;
            try {
                found = ConsensusRecords.look(chain.file, newest);
            } catch (RuntimeException e) {
                out.printf("  %s: the consensus records cannot be read: %s%n", chain.file, e);
                unread.add(chain.file);
                continue;
            }
            out.printf("  %s: %s%n", chain.file, switch (found.held()) {
                case LOG -> "the seat of: %s, log whole, entries: %s".formatted(found.member(), found.entries());
                case KEY -> "the seat of: %s, not taken yet".formatted(found.member());
                case DAMAGED -> "no seat, the log is damaged";
                case OTHERS -> "no seat, the log is of another key";
                case NONE -> "no seat";
                case NOTHING -> "no seat, there is no directory: " + chain.file + ".consensus";
            });
            if (found.member() != null && !held.add(found.member())) {
                out.println("  This seat is there twice. Only one copy may ever be started.");
                twice = true;
            }
        }
        var missing = new TreeSet<>(seats);
        missing.removeAll(held);
        out.printf("Seats that these stores can take: %s, missing: %s%n", held.size(), missing);
        var enough = held.size() >= needed;
        if (!one || twice) {
            out.println("Do not start any of these members before that is decided.");
        } else if (!enough) {
            out.println("The chain cannot go on with these members alone.");
        } else if (unread.isEmpty()) {
            out.println("The chain can go on with these members.");
        } else {
            out.println("These are enough seats, if no newer committee is in what could not be read.");
        }
        if (enough) {
            out.printf("This is of the committee of block: %s. If it was about to be replaced, the next one needs a "
                       + "quorum of its own.%n", newest.height());
        }
        if (!unread.isEmpty()) {
            out.println("Not read: " + unread + ". A newer committee or more seats may be there.");
        }
        return enough && one && !twice && unread.isEmpty();
    }

    /** What two stores have of the same height has to be the same */
    private boolean isOneChain(List<Chain> chains) {
        var one = true;
        for (int i = 0; i < chains.size(); i++) {
            for (var b : chains.subList(i + 1, chains.size())) {
                var a = chains.get(i);
                var differs = a.hashes.entrySet()
                                      .stream()
                                      .filter(e -> !b.hashes.getOrDefault(e.getKey(), e.getValue()).equals(e.getValue()))
                                      .map(Map.Entry::getKey)
                                      .min(Comparator.naturalOrder());
                if (differs.isPresent()) {
                    out.printf("%s and %s differ at block: %s. A person has to decide which of them counts.%n", a.file,
                               b.file, differs.get());
                    one = false;
                }
            }
        }
        return one;
    }

    /** @return what the store has, or null if it cannot be read or has no committee */
    private Chain read(File file) {
        if (!file.isFile()) {
            out.println(file + ": no such file");
            unread.add(file);
            return null;
        }
        try {
            var mvStore = new Parameters.MvStoreBuilder().setFileName(file).setReadOnly(true).build();
            try {
                return read(file, new MVBlockStore(digestAlgorithm, mvStore));
            } finally {
                mvStore.closeImmediately();
            }
        } catch (RuntimeException e) {
            out.println(file + ": cannot be read, or its member is running: " + e.getMessage());
            unread.add(file);
            return null;
        }
    }

    private Chain read(File file, BlockStore store) {
        var head = store.getLastBlock();
        if (head == null) {
            out.println(file + ": no blocks");
            return null;
        }
        var by = viewOf(head, store, digestAlgorithm);
        out.printf("%s%n  newest block: %s %s hash: %s%n", file, head.height(), head.block.getBodyCase(), head.hash);
        if (by == null) {
            out.println("  the block with its committee is missing");
            unread.add(file);
            return null;
        }
        // The founders sign the genesis with the keys of their identities, which are not looked up here
        var needed = head.block.hasGenesis() ? 0 : Committee.toleranceOf(seatsOf(by).size()) + 1;
        var certified = StoredChain.certifications(head, committeeOf(by), digestAlgorithm.getOrigin());
        if (needed > 0) {
            out.printf("  certified by: %s of: %s, needed: %s%n", certified, seatsOf(by).size(), needed);
        }
        if (certified < needed || !HashedBlock.hasOwnBody(head.block, digestAlgorithm)) {
            out.println("  so the block does not count, and this store is not used");
            unread.add(file);
            return null;
        }
        String without = null;
        if (store.isJoining()) {
            without = "its member had not finished joining";
        } else if (store.hash(ULong.valueOf(0)) == null) {
            without = "it has no genesis to start from";
        }
        var view = head.block.hasReconfigure() ? head : by;
        out.printf("  committee of block: %s hash: %s seats: %s%n", view.height(), view.hash, seatsOf(view));
        return new Chain(file, head, view, new HashMap<>(store.hashes()), without);
    }

    /** @param without - why the member cannot start on this store, or null if it can */
    private record Chain(File file, HashedCertifiedBlock head, HashedCertifiedBlock view,
                         Map<ULong, Digest> hashes, String without) {
    }
}

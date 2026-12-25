/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.ConsensusNote;
import com.hellblazer.delos.choam.proto.SignedBlock;
import com.hellblazer.delos.choam.proto.Source;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.membership.Member;
import org.joou.ULong;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the member of a committee writes in its consensus log, besides consensus itself, and finds there when it starts
 * again:
 * <ul>
 *   <li>the blocks it has signed, so that it never signs another block for the height of one</li>
 *   <li>the checkpoint it made at the start of the view. Its state has gone on since, or has been rebuilt, and the
 *   checkpoint of that need not be the same to the byte</li>
 *   <li>the keys of the members it knew. A unit made before the stop can have transactions of a member which does not
 *   come back, and is of no use to the others unless they can verify those</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
final class ConsensusNotes {
    private final Block                 checkpoint; // null if there was none
    private final ConsensusLog          journal;
    private final Set<Digest>           known   = ConcurrentHashMap.newKeySet();
    private final Map<ULong, Digest>    signed  = new HashMap<>(); // those from before the restart
    private final Map<Digest, Verifier> sources = new HashMap<>(); // those from before the restart
    private       boolean               differs; // confined to the thread that makes the blocks

    ConsensusNotes(ConsensusLog journal) {
        this.journal = journal;
        Block made = null;
        for (var entry : journal.entries()) {
            if (entry.getEntryCase() != LogEntry.EntryCase.NOTE) {
                continue;
            }
            var note = parse(entry);
            switch (note.getNoteCase()) {
            case SIGNED -> signed.put(ULong.valueOf(note.getSigned().getHeight()),
                                      Digest.from(note.getSigned().getHash()));
            case CHECKPOINT -> made = note.getCheckpoint();
            case SOURCE -> sources.put(Digest.from(note.getSource().getId()), new DefaultVerifier(
            note.getSource().getKeysList().stream().map(QualifiedBase64::publicKey).toList()));
            default -> {
            }
            }
        }
        checkpoint = made;
        known.addAll(sources.keySet());
    }

    static LogEntry entry(ConsensusNote note) {
        return LogEntry.newBuilder().setNote(note.toByteString()).build();
    }

    static ConsensusNote parse(LogEntry entry) {
        try {
            return ConsensusNote.parseFrom(entry.getNote());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("The consensus log has a note which is none", e);
        }
    }

    /** The checkpoint this member made for the view before it stopped, null if it had not */
    Block checkpoint() {
        return checkpoint;
    }

    void checkpointed(Block made) {
        journal.append(entry(ConsensusNote.newBuilder().setCheckpoint(made).build()));
    }

    /** Keep the keys of the member, if it is not known already and can name them */
    void knows(Member member) {
        if (known.contains(member.getId())) {
            return;
        }
        var keys = member.getKeys();
        if (!keys.isEmpty() && known.add(member.getId())) {
            var source = Source.newBuilder().setId(member.getId().toDigeste());
            keys.forEach(k -> source.addKeys(QualifiedBase64.bs(k)));
            journal.append(entry(ConsensusNote.newBuilder().setSource(source).build()));
        }
    }

    /**
     * This member is about to sign the block. The note is in the log before the signature is given to consensus, which
     * syncs the log before any other member can have it.
     *
     * @return false if it must not, having signed another for that height. It then has the wrong blocks, and is to sign
     * none after that either.
     */
    boolean maySign(HashedBlock block) {
        if (differs) {
            return false;
        }
        var before = signed.get(block.height());
        if (before == null) {
            journal.append(entry(ConsensusNote.newBuilder()
                                              .setSigned(SignedBlock.newBuilder()
                                                                    .setHeight(block.height().longValue())
                                                                    .setHash(block.hash.toDigeste()))
                                              .build()));
            return true;
        }
        differs = !before.equals(block.hash);
        return !differs;
    }

    /** Whether the transaction is from a member known before the restart, by the keys that had */
    boolean vouches(Transaction transaction) {
        try {
            var source = sources.get(Digest.from(transaction.getSource()));
            return source != null && Session.verify(transaction, source);
        } catch (RuntimeException e) {
            return false; // a source or signature that does not decode
        }
    }
}

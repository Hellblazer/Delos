/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.ConsensusNote;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.View;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.proto.LogEntry;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a member based its part in the assembly of the next view on, and which consensus does not order: the views it
 * held and the joins it could verify. A member that starts again goes through the assembly again, and must come to the
 * same slate, though by then the membership can be another.
 *
 * @author hal.hildebrand
 */
final class AssemblyNotes {
    private final Set<SignedViewMember> joins = ConcurrentHashMap.newKeySet();
    private final ConsensusLog          journal;
    private final Map<Digest, View>     views = new ConcurrentHashMap<>();

    AssemblyNotes(ConsensusLog journal) {
        this.journal = journal;
        journal.entries().stream().filter(e -> e.getEntryCase() == LogEntry.EntryCase.NOTE).forEach(e -> {
            var note = parse(e);
            switch (note.getNoteCase()) {
            case VIEW -> views.putIfAbsent(Digest.from(note.getView().getDiadem()), note.getView());
            case JOIN -> joins.add(note.getJoin());
            default -> {
            }
            }
        });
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

    /** This member holds the view */
    void held(View view) {
        if (views.putIfAbsent(Digest.from(view.getDiadem()), view) == null) {
            journal.append(entry(ConsensusNote.newBuilder().setView(view).build()));
        }
    }

    /** This member has verified the join */
    void verified(SignedViewMember join) {
        if (joins.add(join)) {
            journal.append(entry(ConsensusNote.newBuilder().setJoin(join).build()));
        }
    }

    /** The view as this member held it, null if it has not */
    View viewOf(Digest diadem) {
        return views.get(diadem);
    }

    boolean wasVerified(SignedViewMember join) {
        return joins.contains(join);
    }
}

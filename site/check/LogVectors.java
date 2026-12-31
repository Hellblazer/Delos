// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The read on the page against KeyLogs. It is not public, so compile this one into its package:
//   javac -cp CLASSPATH_OF_THOTH -d out check/LogVectors.java; java -cp out:CLASSPATH_OF_THOTH com.hellblazer.delos.thoth.LogVectors > vectors.txt
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.*;

import java.security.SecureRandom;
import java.util.*;

public class LogVectors {
    public static void main(String[] args) throws Exception {
        var random = new Random(42);
        for (int log = 0; log < 60; log++) {
            var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
            var id = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom()).newIdentifier();
            var kinds = new StringBuilder("e");
            for (int i = 0; i < 7; i++) {
                if (random.nextBoolean()) {
                    id.rotate();
                    kinds.append('r');
                } else {
                    id.seal(InteractionSpecification.newBuilder());
                    kinds.append('i');
                }
            }
            var events = kerl.kerl(id.getIdentifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).toList();
            for (int c = 0; c < 50; c++) {
                int t = 1 + random.nextInt(3), needed = 2 * t + 1, top = 1 + random.nextInt(8);
                var logs = new KeyLogs(id.getIdentifier(), needed, t, DigestAlgorithm.DEFAULT);
                var answers = new ArrayList<String>();
                Optional<KeyState> told = Optional.empty();
                for (int a = needed + random.nextInt(t + 1); a > 0; a--) {
                    int n = Math.max(0, top - random.nextInt(4));
                    told = logs.add(KERL_.newBuilder().addAllEvents(events.subList(0, n)).build());
                    answers.add(String.valueOf(n));
                }
                System.out.println("v " + kinds + " " + needed + " " + t + " " + String.join(",", answers) + " "
                                   + told.map(s -> s.getSequenceNumber().longValue() + 1).orElse(0L));
            }
        }
    }
}

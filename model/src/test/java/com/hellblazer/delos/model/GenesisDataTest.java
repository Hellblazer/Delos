/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.event.proto.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The founders of a domain have to make the same genesis block, each in a process of its own
 *
 * @author hal.hildebrand
 */
public class GenesisDataTest {
    /** Prints the hash of the migration that this process makes */
    public static class Founder {
        public static void main(String[] args) {
            System.out.println("migration: " + DigestAlgorithm.DEFAULT.digest(Domain.boostrapMigration().toByteString()));
        }
    }

    /** The clocks of the two show different times, so that the test need not wait for the time to change */
    @Test
    public void separateProcessesMakeTheSameMigration() throws Exception {
        assertEquals(founder("Asia/Tokyo"), founder("America/Los_Angeles"));
    }

    /** What a founder says of itself must not keep the others from making the genesis */
    @Test
    public void anEventThatCannotBeReadLeavesOutThatFounder() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var kerl = KERL_.newBuilder();
        var identifier = stereotomy.newIdentifier();
        identifier.getKerl().forEach(e -> kerl.addEvents(e.toKeyEvente()));
        var id = identifier.getIdentifier().getDigest();
        var mutator = new Mutator(null, null);

        assertEquals(1, Domain.manifest(id, kerl.build(), mutator, DigestAlgorithm.DEFAULT).size());

        assertNull(Domain.manifest(id, kerl.clone().addEvents(KeyEventWithAttachments.getDefaultInstance()).build(),
                                   mutator, DigestAlgorithm.DEFAULT), "no event at all");
        var unreadable = InceptionEvent.newBuilder().setIdentifier(Ident.getDefaultInstance());
        assertNull(Domain.manifest(id, kerl.clone()
                                           .addEvents(KeyEventWithAttachments.newBuilder().setInception(unreadable))
                                           .build(), mutator, DigestAlgorithm.DEFAULT), "an empty event");

        var other = stereotomy.newIdentifier().getKerl().getFirst().toKeyEvente();
        assertNull(Domain.manifest(id, kerl.clone().addEvents(other).build(), mutator, DigestAlgorithm.DEFAULT),
                   "an event of another identifier");
    }

    private static String founder(String zone) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                         "-Duser.timezone=" + zone, "-cp", System.getProperty("java.class.path"),
                                         Founder.class.getName()).redirectErrorStream(true).start();
        try {
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), output);
            return output.lines().filter(l -> l.startsWith("migration: ")).findFirst().orElseThrow();
        } finally {
            process.destroyForcibly();
        }
    }
}

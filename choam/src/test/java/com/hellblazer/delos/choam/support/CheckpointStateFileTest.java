/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The state file of a checkpoint is removed also when the checkpoint cannot be stored.
 *
 * @author hal.hildebrand
 */
public class CheckpointStateFileTest {

    @Test
    public void removedWhenTheCheckpointCannotBeStored(@TempDir Path dir) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        var store = mock(BlockStore.class);
        when(store.putCheckpoint(any(), any(), any())).thenThrow(new IllegalStateException("store failed"));
        var manager = new CheckpointManagerImpl(store, params);

        var returned = Files.writeString(dir.resolve("returned"), "checkpoint state").toFile();
        assertThrows(IllegalStateException.class,
                     () -> manager.createCheckpointAndGet(ULong.valueOf(1), returned));
        assertFalse(returned.exists(), "state file left behind");

        var notReturned = Files.writeString(dir.resolve("not-returned"), "checkpoint state").toFile();
        assertThrows(IllegalStateException.class, () -> manager.createCheckpoint(ULong.valueOf(2), notReturned));
        assertFalse(notReturned.exists(), "state file left behind");
    }
}

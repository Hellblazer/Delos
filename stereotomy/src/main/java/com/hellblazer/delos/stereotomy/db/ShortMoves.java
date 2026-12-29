/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.db;

import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.SingleFileStore;

import java.util.Map;

/**
 * The file of an MVStore in which H2 moves little at a time.
 * <p>
 * H2 moves chunks to close the gaps of a file, in the background, and holds the lock of the store meanwhile: nothing can
 * be committed. By itself it takes up to 38 MB for one such move. With one chunk for each commit these are many, and
 * with {@link WholeChunks} each waits for the disk several times. So a store could stand still for as long as half a
 * minute. Here a move is of a few chunks, and the next one comes in the next round of the background thread.
 *
 * @author hal.hildebrand
 */
public class ShortMoves extends SingleFileStore {
    /** In bytes. A chunk that is larger is moved by itself */
    static final long MOST = 128 * 1024;

    private ShortMoves(Map<String, Object> config) {
        super(config);
    }

    /**
     * Open the store.
     *
     * @param builder  has all other settings, and no file
     * @param name     of the file, as H2 takes it, see {@link WholeChunks#name}
     * @param readOnly the same as set in the builder
     */
    public static MVStore open(MVStore.Builder builder, String name, boolean readOnly) {
        var file = new ShortMoves(Map.copyOf(DataUtils.parseMap(builder.toString())));
        file.open(name, readOnly, null);
        try {
            return builder.adoptFileStore(file).open();
        } catch (RuntimeException | Error e) {
            file.close(); // so that the file can be opened again. H2 may have done so
            throw e;
        }
    }

    @Override
    public void compactMoveChunks(int targetFillRate, long moveSize, MVStore store) {
        super.compactMoveChunks(targetFillRate, Math.min(moveSize, MOST), store);
    }
}

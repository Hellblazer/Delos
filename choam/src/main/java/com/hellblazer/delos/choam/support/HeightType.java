/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import org.h2.mvstore.DataUtils;
import org.h2.mvstore.WriteBuffer;
import org.h2.mvstore.type.BasicDataType;
import org.joou.ULong;

import java.nio.ByteBuffer;

/**
 * The height of a block. A map without a type for its keys finds it out from each key and keeps the last one it found,
 * so that two threads which are the first to read the map can get in each other's way.
 *
 * @author hal.hildebrand
 */
public class HeightType extends BasicDataType<ULong> {

    @Override
    public int compare(ULong a, ULong b) {
        return a.compareTo(b);
    }

    @Override
    public ULong[] createStorage(int size) {
        return new ULong[size];
    }

    @Override
    public int getMemory(ULong height) {
        return 24;
    }

    @Override
    public ULong read(ByteBuffer buff) {
        return ULong.valueOf(DataUtils.readVarLong(buff));
    }

    @Override
    public void write(WriteBuffer buff, ULong height) {
        buff.putVarLong(height.longValue());
    }
}

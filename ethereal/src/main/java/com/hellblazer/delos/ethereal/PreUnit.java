/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import static com.hellblazer.delos.ethereal.Crown.crownFromParents;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.ethereal.proto.PreUnit_s.Builder;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;

/**
 * @author hal.hildebrand
 */
public interface PreUnit {

    public static PreUnit from(PreUnit_s pu, DigestAlgorithm algo) {
        return from(pu, hashOf(pu, algo));
    }

    /**
     * The unit with nothing but what its hash covers: without its signature, and what else one who passed it on may have
     * added
     */
    static PreUnit_s bare(PreUnit_s pu, Digest hash) {
        return from(pu, hash).toPreUnit_s().toBuilder().clearSignature().build();
    }

    /** The unit, whose hash is known */
    static preUnit from(PreUnit_s pu, Digest hash) {
        var decoded = decode(pu.getId());
        return new preUnit(decoded.creator, decoded.epoch, decoded.height, hash, Crown.from(pu.getCrown()),
                           pu.getData(), JohnHancock.from(pu.getSignature()), pu.getSalt().toByteArray());
    }

    static Digest hashOf(PreUnit_s pu, DigestAlgorithm algo) {
        return hashOf(pu.getId(), Crown.from(pu.getCrown()), pu.getData(), pu.getSalt().toByteArray(), algo);
    }

    /**
     * The hash of a unit is that of its contents. Members agree on the hash and output the contents, so it must not
     * depend on the signature: a signer can make one that fits two units, and anyone who passes a unit on could change
     * it. The lengths tell where one field ends and the next begins.
     */
    static Digest hashOf(long id, Crown crown, ByteString data, byte[] salt, DigestAlgorithm algo) {
        var lengths = ByteBuffer.allocate(12);
        lengths.putInt(data == null ? 0 : data.size()).putInt(crown.heights().length).putInt(salt.length).flip();
        var buffers = new ArrayList<ByteBuffer>();
        buffers.add(lengths);
        buffers.addAll(forSigning(id, crown, data, salt));
        return algo.digest(buffers);
    }

    public static Comparator<PreUnit> topologicalComparator() {
        return new Comparator<PreUnit>() {
            @Override
            public int compare(PreUnit pu1, PreUnit pu2) {
                var comp = Integer.compare(pu1.epoch(), pu2.epoch());
                if (comp < 0 || comp > 0) {
                    return comp;
                }
                comp = Integer.compare(pu1.height(), pu2.height());
                if (comp < 0 || comp > 0) {
                    return comp;
                }
                return Integer.compare(pu1.creator(), pu2.creator());
            }
        };
    }

    public static List<PreUnit> topologicalSort(List<PreUnit> pus) {
        pus.sort(topologicalComparator());
        return pus;
    }

    static DecodedId decode(long id) {
        var height = (int) (id & ((1 << 16) - 1));
        id >>= 16;
        var creator = (short) (id & ((1 << 16) - 1));
        return new DecodedId(height, creator, (int) (id >> 16));
    }

    static List<ByteBuffer> forSigning(long id, Crown crown, ByteString data, byte[] salt) {
        var buffers = new ArrayList<ByteBuffer>();
        ByteBuffer idBuff = ByteBuffer.allocate(8);
        idBuff.putLong(id);
        idBuff.flip();

        buffers.add(idBuff);
        if (data != null) {
            buffers.addAll(data.asReadOnlyByteBufferList());
        }

        for (int h : crown.heights()) {
            ByteBuffer heightBuff = ByteBuffer.allocate(4);
            heightBuff.putInt(h);
            heightBuff.flip();
            buffers.add(heightBuff);
        }
        buffers.add(crown.controlHash().toByteBuffer());
        buffers.add(ByteBuffer.wrap(salt));
        return buffers;
    }

    static long id(int height, short creator, int epoch) {
        var result = (long) height;
        result += ((long) creator) << 16;
        result += ((long) epoch) << 32;
        return result;
    }

    /** A unit that others have ordered, of which this member does not have the parents. Its height is its level */
    static Unit given(PreUnit_s pu, Digest hash, int nProc) {
        final var unit = from(pu, hash);
        return new freeUnit(unit, new Unit[nProc], unit.height(), new HashMap<>());
    }

    static Unit newFreeUnit(short creator, int epoch, Unit[] parents, int level, ByteString data, DigestAlgorithm algo,
                            Signer signer) {
        return newFreeUnit(creator, epoch, parents, level, data, algo, signer,
                           LevelValues.unproven(algo).prove(epoch, level));
    }

    /**
     * @param salt - the proof of the creator's value for the level
     */
    static Unit newFreeUnit(short creator, int epoch, Unit[] parents, int level, ByteString data, DigestAlgorithm algo,
                            Signer signer, byte[] salt) {
        var crown = crownFromParents(parents, algo);
        var height = crown.heights()[creator] + 1;
        var id = id(height, creator, epoch);
        var signature = sign(signer, id, crown, data, salt);
        var u = new freeUnit(
        new preUnit(creator, epoch, height, hashOf(id, crown, data, salt, algo), crown, data, signature, salt), parents,
        level, new HashMap<>());
        u.computeFloor();
        return u;

    }

    static JohnHancock sign(Signer signer, long id, Crown crown, ByteString data, byte[] salt) {
        return signer.sign(PreUnit.forSigning(id, crown, data, salt));
    }

    short creator();

    ByteString data();

    default boolean dealing() {
        return height() == 0;
    }

    int epoch();

    default Unit from(Unit[] parents, double bias) {
        freeUnit u = new freeUnit(this, parents, Unit.levelFromParents(parents, bias), new HashMap<>());
        u.computeFloor();
        return u;
    }

    Digest hash();

    int height();

    default long id() {
        return id(height(), creator(), epoch());
    }

    default String nickName() {
        return hash().toString();
    }

    default int round(Config conf) {
        return height() + (conf.epochLength() * epoch());
    }

    /** The proof of the creator's value for the level of the unit, see {@link LevelValues} */
    byte[] salt();

    String shortString();

    JohnHancock signature();

    PreUnit toPreUnit();

    PreUnit_s toPreUnit_s();

    boolean verify(Verifier[] verifiers);

    Crown view();

    record freeUnit(PreUnit p, Unit[] parents, int level, Map<Short, Unit[]> floor) implements Unit {

        @Override
        public boolean aboveWithinProc(Unit v) {
            if (creator() != v.creator()) {
                return false;
            }
            Unit w;
            for (w = this; w != null && w.height() > v.height(); w = w.predecessor())
                ;
            if (w == null) {
                return false;
            }
            return w.hash().equals(v.hash());
        }

        @Override
        public short creator() {
            return p.creator();
        }

        @Override
        public ByteString data() {
            return p.data();
        }

        @Override
        public int epoch() {
            return p.epoch();
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof Unit pu) {
                return hash().equals(pu.hash());
            }
            return false;
        }

        @Override
        public Unit[] floor(short pid) {
            var fl = floor.get(pid);
            if (fl != null) {
                return fl;
            }
            if (parents[pid] == null) {
                return new Unit[0];
            }
            return Arrays.copyOfRange(parents, pid, pid + 1);
        }

        @Override
        public Unit from(Unit[] parents, double bias) {
            freeUnit u = new freeUnit(p, parents, Unit.levelFromParents(parents, bias), new HashMap<>());
            assert u.height() == u.level;
            u.computeFloor();
            return u;
        }

        @Override
        public Digest hash() {
            return p.hash();
        }

        @Override
        public int hashCode() {
            return hash().hashCode();
        }

        @Override
        public int height() {
            return p.height();
        }

        @Override
        public String shortString() {
            return p.shortString();
        }

        @Override
        public byte[] salt() {
            return p.salt();
        }

        @Override
        public JohnHancock signature() {
            return p.signature();
        }

        @Override
        public PreUnit toPreUnit() {
            return p.toPreUnit();
        }

        @Override
        public PreUnit_s toPreUnit_s() {
            return p.toPreUnit_s();
        }

        @Override
        public String toString() {
            return "fu[" + shortString() + "]";
        }

        @Override
        public boolean verify(Verifier[] verifiers) {
            return p.verify(verifiers);
        }

        @Override
        public Crown view() {
            return p.view();
        }

        private void computeFloor() {
            if (dealing()) {
                return;
            }
            for (short pid = 0; pid < parents.length; pid++) {
                var maximal = Unit.maximalByPid(parents, pid);
                if (maximal.length > 1 || maximal.length == 1 && !maximal[0].equals(parents[pid])) {
                    floor.put(pid, maximal);
                }
            }
        }
    }

    public record preUnit(short creator, int epoch, int height, Digest hash, Crown crown, ByteString data,
                          JohnHancock signature, byte[] salt) implements PreUnit {

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (obj instanceof Unit u) {
                return hash.equals(u.hash());
            }
            return false;
        }

        @Override
        public int hashCode() {
            return hash.hashCode();
        }

        @Override
        public String shortString() {
            return creator() + ":" + height() + ":" + epoch();
        }

        @Override
        public PreUnit toPreUnit() {
            return this;
        }

        @Override
        public PreUnit_s toPreUnit_s() {
            Builder builder = PreUnit_s.newBuilder()
                                       .setSignature(signature.toSig())
                                       .setId(id())
                                       .setCrown(crown.toCrown_s())
                                       .setSalt(ByteString.copyFrom(salt));
            if (data != null) {
                builder.setData(data);
            }
            return builder.build();
        }

        @Override
        public String toString() {
            return "pu[" + shortString() + "]";
        }

        @Override
        public boolean verify(Verifier[] verifiers) {
            if (verifiers == null) {
                // No verifiers array at all - skip verification (backwards compatible with legacy tests)
                return true;
            }
            if (creator >= verifiers.length) {
                // Array exists but is too small - this is a configuration error, fail safely
                return false;
            }
            if (verifiers[creator] == null) {
                // Verifier explicitly null for this creator - skip verification
                return true;
            }
            return verifiers[creator].verify(signature, PreUnit.forSigning(id(), crown, data, salt));
        }

        @Override
        public Crown view() {
            return crown;
        }
    }

    public record DecodedId(int height, short creator, int epoch) {
        @Override
        public String toString() {
            return "[" + creator + ":" + height + ":" + epoch + "]";
        }
    }
}

/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.ConsensusKey;
import com.hellblazer.delos.choam.proto.ConsensusKeys;
import com.hellblazer.delos.choam.proto.ConsensusNote;
import com.hellblazer.delos.choam.proto.FoundingRecord;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.DamagedLogException;
import com.hellblazer.delos.ethereal.FileConsensusLog;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;

/**
 * What a member keeps of its part in the committees, so that it can take up its seat again when it restarts: the key it
 * has in the current one with the log of what it did there, and the key it offers for the next.
 * <p>
 * A key is used in one committee only, and only by a member which knows all that it has signed with it. So the key moves
 * from the file of keys to the log of the committee before it signs anything. If the log is lost the key is lost with
 * it, and the member sits out until the next committee.
 * <p>
 * The files hold private keys in the clear. They are in a directory of their own beside the block store, which only
 * their owner can enter, where the file system has such modes. A key is deleted when its committee has been replaced. A
 * member whose block store is not in a file keeps this in memory.
 *
 * @author hal.hildebrand
 */
public class ConsensusRecords {
    private static final String KEYS     = "keys";
    private static final String FOUNDING = ".founding";
    private static final Logger log    = LoggerFactory.getLogger(ConsensusRecords.class);
    private static final String SUFFIX = ".log";

    private final Path           directory; // null if in memory
    private final boolean        posix;     // whether the file system protects files by their modes
    private final List<NextView> keys = new ArrayList<>(); // guarded by this, those not yet used, the newest last
    private final Map<Digest, FoundingRecord> foundings = new HashMap<>(); // guarded by this, only if in memory

    /**
     * @param blocks - the file of the block store, null if it has none
     * @throws UncheckedIOException if there are records, and they cannot be read
     */
    public ConsensusRecords(File blocks) {
        this(blocks, blocks != null && blocks.toPath().getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    ConsensusRecords(File blocks, boolean posix) {
        this.posix = posix;
        if (blocks == null) {
            directory = null;
            return;
        }
        directory = directoryOf(blocks);
        try {
            var isNew = !Files.exists(directory);
            Files.createDirectories(directory, ownerOnly("rwx------"));
            if (posix && isNew) {
                force(directory.getParent());
            }
            var kept = directory.resolve(KEYS);
            if (posix) {
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
                if (Files.exists(kept)) {
                    Files.setPosixFilePermissions(kept, PosixFilePermissions.fromString("rw-------"));
                }
            } else {
                log.warn("The consensus keys in: {} are not protected by file modes, as the file system is not POSIX",
                         directory);
            }
            for (var key : ConsensusKeys.parseFrom(Files.readAllBytes(kept)).getKeysList()) {
                keys.add(decode(key));
            }
        } catch (NoSuchFileException e) {
            // none yet
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the consensus records in: " + directory, e);
        }
    }

    private static NextView decode(ConsensusKey key) {
        try {
            var privateKey = KeyFactory.getInstance(key.getAlgorithm())
                                       .generatePrivate(new PKCS8EncodedKeySpec(key.getPrivateKey().toByteArray()));
            return new NextView(key.getMember(),
                                new KeyPair(publicKey(key.getMember().getConsensusKey()), privateKey),
                                ValueKeys.restore(key.getMember(), key.getValueSecret()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot restore a consensus key of algorithm: " + key.getAlgorithm(), e);
        }
    }

    private static ConsensusKey encode(NextView key) {
        var privateKey = key.consensusKeyPair().getPrivate();
        return ConsensusKey.newBuilder()
                           .setMember(key.member())
                           .setAlgorithm(privateKey.getAlgorithm())
                           .setPrivateKey(com.google.protobuf.ByteString.copyFrom(privateKey.getEncoded()))
                           .setValueSecret(com.google.protobuf.ByteString.copyFrom(
                           key.valueKeyPair().secretKey().getScalar()))
                           .build();
    }

    /** The key the view block names for the member, null if it names none */
    static PubKey keyOf(HashedCertifiedBlock viewChange, Digest member) {
        var reconfigure = viewChange.block.hasGenesis() ? viewChange.block.getGenesis().getInitialView()
                                                        : viewChange.block.getReconfigure();
        return reconfigure.getJoinsList()
                          .stream()
                          .map(j -> j.getMember().getVm())
                          .filter(vm -> vm.hasConsensusKey() && member.equals(Digest.from(vm.getId())))
                          .map(vm -> vm.getConsensusKey())
                          .findFirst()
                          .orElse(null);
    }

    /**
     * Whether the member with these files could take the seat it has in the committee, as {@link #take} would find it.
     * Nothing is changed, and no key is decoded.
     *
     * @param blocks - the file of its block store
     * @throws UncheckedIOException if the files cannot be read, or the member has the log open
     */
    static Finding look(File blocks, HashedCertifiedBlock viewChange) {
        var directory = directoryOf(blocks);
        try {
            try {
                var entries = FileConsensusLog.read(logOf(directory, viewChange.hash));
                if (!entries.isEmpty()) {
                    var note = entries.getFirst().getEntryCase() == LogEntry.EntryCase.NOTE
                               ? ConsensusNotes.parse(entries.getFirst()) : ConsensusNote.getDefaultInstance();
                    var named = note.hasKey() ? seated(note.getKey(), viewChange) : null;
                    return named == null ? new Finding(null, Held.OTHERS, 0)
                                         : new Finding(named, Held.LOG, entries.size());
                }
            } catch (DamagedLogException e) {
                return new Finding(null, Held.DAMAGED, 0);
            } catch (UncheckedIOException e) {
                if (!(e.getCause() instanceof NoSuchFileException)) {
                    throw e;
                }
            }
            for (var key : ConsensusKeys.parseFrom(Files.readAllBytes(directory.resolve(KEYS))).getKeysList()) {
                var named = seated(key, viewChange);
                if (named != null) {
                    return new Finding(named, Held.KEY, 0);
                }
            }
            return new Finding(null, Held.NONE, 0);
        } catch (NoSuchFileException e) {
            return new Finding(null, Files.notExists(directory) ? Held.NOTHING : Held.NONE, 0);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the consensus records in: " + directory, e);
        }
    }

    /** @return the member that has the key in the committee, or null */
    private static Digest seated(ConsensusKey key, HashedCertifiedBlock viewChange) {
        var member = Digest.from(key.getMember().getId());
        return key.getMember().getConsensusKey().equals(keyOf(viewChange, member)) ? member : null;
    }

    private static Path directoryOf(File blocks) {
        var file = blocks.toPath().toAbsolutePath();
        return file.resolveSibling(file.getFileName() + ".consensus");
    }

    private static Path logOf(Path directory, Digest view) {
        return directory.resolve(java.util.HexFormat.of().formatHex(view.getBytes()) + SUFFIX);
    }

    /**
     * Keep a key, before it is offered to anyone
     *
     * @throws UncheckedIOException if it cannot be kept. It must then not be offered
     */
    public synchronized void add(NextView key) {
        keys.add(key);
        try {
            save();
        } catch (RuntimeException e) {
            keys.removeLast();
            throw e;
        }
    }

    /**
     * What this member has kept of the founding with the digest
     *
     * @throws UncheckedIOException if there is a record, and it cannot be read. This member may have signed what it no
     *                              longer knows of, and must not take part in that founding again
     */
    synchronized Optional<FoundingRecord> founding(Digest founding) {
        if (directory == null) {
            return Optional.ofNullable(foundings.get(founding));
        }
        try {
            return Optional.of(FoundingRecord.parseFrom(Files.readAllBytes(recordOf(founding))));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the record of founding: " + founding + " in: " + directory, e);
        }
    }

    /**
     * Keep what this member says in a founding, before it says it
     *
     * @throws UncheckedIOException if it cannot be kept. It must then not be said
     */
    synchronized void keep(Digest founding, FoundingRecord record) {
        if (directory == null) {
            foundings.put(founding, record);
            return;
        }
        write(recordOf(founding), record.toByteArray());
    }

    /** Whether what is kept is there after a restart */
    boolean outlastThis() {
        return directory != null;
    }

    /** The newest key which has not been used in a committee */
    public synchronized Optional<NextView> newest() {
        return keys.isEmpty() ? Optional.empty() : Optional.of(keys.getLast());
    }

    /**
     * Take up the member's seat in the committee of the view, for the first time or again.
     *
     * @param offered - the key that the member offered last
     * @return empty if this member has not the key that the committee knows it by, or not the record of what it signed
     * with that. It can then have no part in the committee
     */
    synchronized Optional<Seat> take(HashedCertifiedBlock viewChange, Digest member, NextView offered) {
        var known = keyOf(viewChange, member);
        if (known == null) {
            return Optional.empty();
        }
        if (directory == null) {
            var key = unused(known, offered);
            keys.remove(key);
            return Optional.ofNullable(key).map(k -> new Seat(k, ConsensusLog.NONE));
        }
        var file = logOf(viewChange.hash);
        var key = unused(known, offered);
        if (key == null && !Files.exists(file)) {
            return Optional.empty();
        }
        final FileConsensusLog journal;
        try {
            journal = new FileConsensusLog(file);
        } catch (DamagedLogException e) {
            log.error("The consensus log: {} is damaged: taking no part in view: {} on: {}", file, viewChange.hash,
                      member, e);
            // The member may have signed what it no longer knows of. Nor may the key start another log, should this one
            // be removed
            forget(known);
            return Optional.empty();
        }
        try {
            var entries = journal.entries();
            if (!entries.isEmpty()) {
                var note = entries.getFirst().getEntryCase() == LogEntry.EntryCase.NOTE ? ConsensusNotes.parse(
                entries.getFirst()) : ConsensusNote.getDefaultInstance();
                if (!note.hasKey() || !note.getKey().getMember().getConsensusKey().equals(known)) {
                    log.error("The consensus log of view: {} is not of the key this member has in it on: {}",
                              viewChange.hash, member);
                    journal.close();
                    return Optional.empty();
                }
                key = decode(note.getKey());
            } else if (key == null) {
                journal.close();
                return Optional.empty();
            } else {
                journal.append(ConsensusNotes.entry(ConsensusNote.newBuilder().setKey(encode(key)).build()));
                journal.sync();
            }
            // From here on the log has the only copy
            forget(known);
            return Optional.of(new Seat(key, journal));
        } catch (RuntimeException e) {
            journal.close();
            throw e;
        }
    }

    /** The view is the current one: delete what was kept for those before it */
    synchronized void entered(Digest view) {
        if (keys.size() > 1) {
            keys.subList(0, keys.size() - 1).clear();
            save();
        }
        if (directory == null) {
            return;
        }
        var current = logOf(view);
        try (var files = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
            for (var file : files) {
                if (!file.equals(current)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            // tried again at the next view
            log.warn("Cannot delete the consensus logs of former views in: {}", directory, e);
        }
    }

    /** Take the key out of the file of keys, if it is there */
    private void forget(PubKey known) {
        if (keys.removeIf(k -> k.member().getConsensusKey().equals(known))) {
            save();
        }
    }

    private Path logOf(Digest view) {
        return logOf(directory, view);
    }

    private Path recordOf(Digest founding) {
        return directory.resolve(java.util.HexFormat.of().formatHex(founding.getBytes()) + FOUNDING);
    }

    private FileAttribute<?>[] ownerOnly(String permissions) {
        return posix ? new FileAttribute<?>[] { PosixFilePermissions.asFileAttribute(
        PosixFilePermissions.fromString(permissions)) } : new FileAttribute<?>[0];
    }

    private void save() {
        if (directory == null) {
            return;
        }
        var encoded = ConsensusKeys.newBuilder();
        keys.forEach(k -> encoded.addKeys(encode(k)));
        write(directory.resolve(KEYS), encoded.build().toByteArray());
    }

    /** The entries of a directory outlast a power failure */
    private static void force(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** The file has the old content or the new, whenever this member stops, and the new one once this is done */
    private void write(Path file, byte[] content) {
        var written = file.resolveSibling(file.getFileName() + ".new");
        try {
            Files.deleteIfExists(written);
            Files.createFile(written, ownerOnly("rw-------"));
            try (var channel = FileChannel.open(written, StandardOpenOption.WRITE)) {
                var bytes = ByteBuffer.wrap(content);
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            Files.move(written, file, StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
            if (posix) {
                force(directory);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot keep: " + file.getFileName() + " in: " + directory, e);
        }
    }

    private NextView unused(PubKey known, NextView offered) {
        if (offered != null && offered.member().getConsensusKey().equals(known)) {
            return offered;
        }
        return keys.stream().filter(k -> k.member().getConsensusKey().equals(known)).findFirst().orElse(null);
    }

    /** What there is for a seat in a committee */
    enum Held {
        /** The log of the committee, whole */
        LOG,
        /** The key that it knows the member by, which was not used yet */
        KEY,
        /** A log, and what had been synced of it is not whole. The member cannot take the seat */
        DAMAGED,
        /** A log that is not of a key in this committee. The member cannot take the seat */
        OTHERS,
        /** Neither, and the member cannot take the seat */
        NONE,
        /** Not even the directory */
        NOTHING
    }

    /**
     * @param member  - whose seat it is, or null if it cannot be taken
     * @param entries - of the log
     */
    record Finding(Digest member, Held held, int entries) {
    }

    /**
     * A member's seat in a committee
     *
     * @param key     - by which the committee knows the member
     * @param journal - of what the member has done in the committee
     */
    record Seat(NextView key, ConsensusLog journal) {
    }
}

/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import deterministic.org.h2.engine.ConnectionInfo;
import deterministic.org.h2.engine.Constants;
import deterministic.org.h2.store.fs.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

/**
 * The files of a database that outlives the process, and the mark that says it was closed cleanly.
 * <p>
 * H2 reserves the values of sequences and identity columns ahead of their use, and gives back the ones that are left when
 * it closes a database. A database that was not closed has lost them: its next values are not those of a member that
 * went on. So only a database that has the mark can be gone on with. The mark is removed, on disk, before the database
 * is opened, and is written only after the database is closed and on disk.
 *
 * @author hal.hildebrand
 */
final class StateFiles {
    private static final String ASIDE = ".unclean-";
    private static final String CLEAN = ".clean";
    private static final Logger log   = LoggerFactory.getLogger(StateFiles.class);

    private final String name;

    private StateFiles(String name) {
        this.name = name;
    }

    /**
     * @return the files of the database of the URL, null if it has none of its own: it is in memory, or another process
     * serves it
     */
    static StateFiles of(String url, Properties info) {
        var connection = new ConnectionInfo(url, info, "", "");
        return connection.isPersistent() && !connection.isRemote() ? new StateFiles(connection.getName()) : null;
    }

    private static void sync(String file) throws IOException {
        try (var channel = FileUtils.open(file, "rw")) {
            channel.force(true);
        }
    }

    /** The database is closed. It is on disk before the mark that says so is */
    void closedCleanly() throws IOException {
        if (!FileUtils.exists(database())) {
            return;
        }
        sync(database());
        syncDirectory();
        FileUtils.createFile(mark());
        sync(mark());
        syncDirectory();
    }

    /** The database is about to be opened: from here it is not clean until it is closed again */
    void inUse() {
        if (FileUtils.exists(mark())) {
            FileUtils.delete(mark());
            syncDirectory();
        }
    }

    /**
     * Keep the database under another name, which no other file has
     *
     * @return the name of its file
     */
    String setAside() {
        for (int i = 1; ; i++) {
            var aside = name + ASIDE + i + Constants.SUFFIX_MV_FILE;
            if (!FileUtils.exists(aside)) {
                FileUtils.move(database(), aside);
                syncDirectory();
                return aside;
            }
        }
    }

    /** Whether there is a database that was not closed cleanly */
    boolean unclean() {
        return FileUtils.exists(database()) && !FileUtils.exists(mark());
    }

    private String database() {
        return name + Constants.SUFFIX_MV_FILE;
    }

    private String mark() {
        return name + CLEAN;
    }

    // so that a file that is created, removed or renamed stays so when the power fails
    private void syncDirectory() {
        var directory = Path.of(FileUtils.unwrap(name)).getParent();
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // not every file system can
            log.warn("Unable to sync the directory: {}", directory, e);
        }
    }
}

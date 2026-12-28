/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.mem;

import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyKeyStore;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.DestroyFailedException;
import javax.security.auth.Destroyable;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * @author hal.hildebrand
 */
public class MemKeyStore implements StereotomyKeyStore {
    private static final Logger log = LoggerFactory.getLogger(MemKeyStore.class);

    private final Map<KeyCoordinates, KeyPair> keys        = new ConcurrentHashMap<>();
    private final Map<KeyCoordinates, KeyPair> nextKeys    = new ConcurrentHashMap<>();
    private final Map<String, KeyPair>         aliasedKeys = new ConcurrentHashMap<>();
    private final Map<Identifier, UnconfirmedRotation> unconfirmed = new ConcurrentHashMap<>();
    private final Map<Identifier, List<InteractionEvent>> interactions = new ConcurrentHashMap<>();

    @Override
    public Optional<KeyPair> getKey(String alias) {
        return Optional.ofNullable(aliasedKeys.get(alias));
    }

    @Override
    public Optional<KeyPair> getKey(KeyCoordinates keyCoordinates) {
        return Optional.ofNullable(this.keys.get(keyCoordinates));
    }

    @Override
    public Optional<KeyPair> getNextKey(KeyCoordinates keyCoordinates) {
        return Optional.ofNullable(this.nextKeys.get(keyCoordinates));
    }

    @Override
    public void removeKey(KeyCoordinates keyCoordinates) {
        var removed = this.keys.remove(keyCoordinates);
        if (removed != null) {
            destroyKeyPair(removed);
        }
    }

    @Override
    public void removeKey(String alias) {
        var removed = aliasedKeys.remove(alias);
        if (removed != null) {
            destroyKeyPair(removed);
        }
    }

    @Override
    public void removeNextKey(KeyCoordinates keyCoordinates) {
        var removed = this.nextKeys.remove(keyCoordinates);
        if (removed != null) {
            destroyKeyPair(removed);
        }
    }

    /**
     * FIXED (CRIT-6): Destroy private key material when removing keys.
     *
     * If the private key implements Destroyable, explicitly destroy it to
     * prevent memory dumps from recovering the private key material.
     */
    private void destroyKeyPair(KeyPair keyPair) {
        if (keyPair == null) {
            return;
        }
        // The next key of an event is the current one of the rotation that follows it
        if (Stream.of(keys, nextKeys, aliasedKeys).anyMatch(kept -> kept.containsValue(keyPair))) {
            return;
        }
        var privateKey = keyPair.getPrivate();
        if (privateKey instanceof Destroyable d) {
            try {
                // Check if already destroyed
                if (d.isDestroyed()) {
                    log.trace("Private key material already destroyed: {}", privateKey.getClass().getSimpleName());
                    return;
                }
                d.destroy();
                log.trace("Successfully destroyed private key material: {}", privateKey.getClass().getSimpleName());
            } catch (DestroyFailedException e) {
                // Some key implementations (e.g., BouncyCastle) don't support destruction
                // This is expected and not a security issue - the key will be GC'd normally
                log.debug("Key type {} does not support explicit destruction (expected for some implementations): {}",
                         privateKey.getClass().getSimpleName(), e.getMessage());
            } catch (Exception e) {
                // Unexpected exception during destroy
                log.warn("Unexpected error destroying private key material (type: {}): {}",
                        privateKey.getClass().getSimpleName(), e.getMessage(), e);
            }
        }
    }

    @Override
    public void storeKey(String alias, KeyPair keyPair) {
        aliasedKeys.put(alias, keyPair);
    }

    @Override
    public void storeKey(KeyCoordinates coordinates, KeyPair keyPair) {
        this.keys.put(coordinates, keyPair);
    }

    @Override
    public void storeNextKey(KeyCoordinates coordinates, KeyPair keyPair) {
        this.nextKeys.put(coordinates, keyPair);
    }

    @Override
    public List<InteractionEvent> getInteractions(Identifier identifier) {
        return interactions.getOrDefault(identifier, List.of());
    }

    @Override
    public void removeInteractions(Identifier identifier, List<InteractionEvent> removed) {
        var events = removed.stream().map(InteractionEvent::toKeyEvent_).collect(Collectors.toSet());
        interactions.computeIfPresent(identifier, (_, kept) -> {
            var others = kept.stream().filter(e -> !events.contains(e.toKeyEvent_())).toList();
            return others.isEmpty() ? null : others;
        });
    }

    @Override
    public void storeInteraction(InteractionEvent interaction) {
        interactions.merge(interaction.getIdentifier(), List.of(interaction),
                           (kept, added) -> Stream.concat(kept.stream(), added.stream()).toList());
    }

    @Override
    public Optional<UnconfirmedRotation> getUnconfirmed(Identifier identifier) {
        return Optional.ofNullable(unconfirmed.get(identifier));
    }

    @Override
    public void removeUnconfirmed(Identifier identifier) {
        unconfirmed.remove(identifier);
    }

    @Override
    public void storeUnconfirmed(UnconfirmedRotation rotation) {
        unconfirmed.put(rotation.rotation().getIdentifier(), rotation);
    }

}

/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The places for strangers that introduce themselves. All that is known of a stranger is where its connection comes from.
 * <p>
 * When all are taken, one that comes from a site gets a place of another that has at least two more, if one of those can
 * be given up. The site with most gives first, there the network with most, and of its places the newest, as that has the
 * least to lose. So a site cannot hold on to all the places, and none has to give its last one, however many come.
 * <p>
 * This shares the places out, and no more than that. Whoever has as many sites as there are places can still keep others
 * out, as can those of one site a newcomer of the same site, once it has its share. Strangers of one site may have to
 * give places to those of others, and begin again.
 *
 * @author hal.hildebrand
 */
class Places {
    private final int        fromOneNetwork;
    private final int        limit;
    private final LinkedHashSet<Place> taken = new LinkedHashSet<>(); // the oldest first, guarded by this

    /**
     * @param limit          - how many there are
     * @param fromOneNetwork - how many of them one network can have, if there are others or not
     */
    Places(int limit, int fromOneNetwork) {
        this.limit = limit;
        this.fromOneNetwork = fromOneNetwork;
    }

    /** Whoever has one address of IPv6 has all of its network */
    static Object network(SocketAddress address) {
        return prefix(address, 4, 8);
    }

    /** What one owner may well have many networks of */
    static Object site(SocketAddress address) {
        return prefix(address, 3, 6);
    }

    /** @return as many bytes of the address, by its kind */
    private static Object prefix(SocketAddress address, int four, int six) {
        if (!(address instanceof InetSocketAddress inet) || inet.getAddress() == null) {
            return "local";
        }
        return ByteBuffer.wrap(inet.getAddress().getAddress(), 0, inet.getAddress() instanceof Inet6Address ? six : four);
    }

    /**
     * @param giveUp - ends what the place was taken for, at once. False if it cannot now, and goes on. Called with the
     *               lock of this held
     * @return null if there is no place
     */
    synchronized Place enter(SocketAddress address, BooleanSupplier giveUp) {
        var place = new Place(network(address), site(address), giveUp);
        if (taken.stream().filter(p -> p.network.equals(place.network)).count() >= fromOneNetwork) {
            return null;
        }
        if (taken.size() >= limit && !makeRoom(place.site)) {
            return null;
        }
        taken.add(place);
        return place;
    }

    /** One that had to give its place up can leave as well */
    synchronized void leave(Place place) {
        taken.remove(place);
    }

    private boolean makeRoom(Object site) {
        var sites = count(p -> p.site);
        var enough = sites.getOrDefault(site, 0) + 2;
        var networks = count(p -> p.network);
        var given = taken.reversed()
                         .stream()
                         .filter(p -> sites.get(p.site) >= enough)
                         .sorted(Comparator.comparing((Place p) -> sites.get(p.site))
                                           .thenComparing(p -> networks.get(p.network))
                                           .reversed())
                         .filter(p -> p.giveUp.getAsBoolean())
                         .findFirst();
        given.ifPresent(taken::remove);
        return given.isPresent();
    }

    private Map<Object, Integer> count(Function<Place, Object> by) {
        var count = new HashMap<Object, Integer>();
        taken.forEach(p -> count.merge(by.apply(p), 1, Integer::sum));
        return count;
    }

    static final class Place {
        private final BooleanSupplier giveUp;
        private final Object          network;
        private final Object          site;

        private Place(Object network, Object site, BooleanSupplier giveUp) {
            this.network = network;
            this.site = site;
            this.giveUp = giveUp;
        }
    }
}

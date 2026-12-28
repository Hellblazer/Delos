/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.archipelago.Places.Place;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class PlacesTest {
    private static final int LIMIT   = 32;
    private static final int NETWORK = 8;

    private final List<String> gaveUp = new ArrayList<>();
    private final Places       places = new Places(LIMIT, NETWORK);

    @Test
    public void oneNetworkHasSome() {
        for (int i = 0; i < NETWORK; i++) {
            assertNotNull(enter("10.0.0.1"));
        }
        assertNull(enter("10.0.0.1"));
        assertNotNull(enter("10.0.0.2"));
        assertEquals(List.of(), gaveUp);
    }

    /** The one with the most gives, its newest first, and gets none back while all are taken */
    @Test
    public void aSiteCannotHoldAll() {
        fill("10.0.0.");
        assertNotNull(enter("10.0.1.1"));
        assertEquals(List.of("10.0.0.31"), gaveUp);
        assertNull(enter("10.0.0.9"));
        assertEquals(1, gaveUp.size());
    }

    @Test
    public void aSiteOfIPv6CannotHoldAll() {
        fill("2001:db8:0:%s::1");
        assertNotNull(enter("2001:db8:1::1"));
        assertNull(enter("2001:db8:0:99::1"));
        assertEquals(1, gaveUp.size());
    }

    /** However many come after it, from wherever */
    @Test
    public void aLastPlaceIsKept() {
        assertNotNull(enter("192.168.0.1"));
        for (int i = 0; i < 1000; i++) {
            enter("10." + i / 250 + "." + i % 250 + "." + i % 7);
        }
        assertFalse(gaveUp.contains("192.168.0.1"));
        assertEquals(List.of(), gaveUp); // each has one
        assertNull(enter("192.168.1.1"));
    }

    @Test
    public void inAnyOrderTheLimitsHoldAndNoLastPlaceIsTaken() {
        var random = new Random(0x666);
        var held = new ArrayList<Held>();
        for (int i = 0; i < 20_000; i++) {
            if (random.nextInt(4) == 0 && !held.isEmpty()) {
                places.leave(held.remove(random.nextInt(held.size())).place);
                continue;
            }
            var site = random.nextInt(2) * random.nextInt(40);
            var one = new Held(site, random.nextInt(3) > 0);
            one.place = places.enter(address("10.0." + site + "." + random.nextInt(3)), () -> {
                assertTrue(held.stream().filter(h -> h.site == one.site).count() > 1, "its last");
                if (one.waits) {
                    held.remove(one);
                }
                return one.waits;
            });
            if (one.place != null) {
                held.add(one);
            }
            assertTrue(held.size() <= LIMIT, "too many: " + held.size());
        }
    }

    /** One that cannot give its place up at once is passed over */
    @Test
    public void oneThatIsAtWorkKeepsItsPlace() {
        for (int i = 0; i < LIMIT; i++) {
            var name = "10.0.0." + i;
            var works = i != 5;
            assertNotNull(places.enter(address(name), () -> !works && gaveUp.add(name)));
        }
        assertNotNull(enter("10.0.1.1"));
        assertEquals(List.of("10.0.0.5"), gaveUp);
        assertNull(enter("10.0.2.1"));
    }

    /** However many others there take, the one that has several places gives them first */
    @Test
    public void theNetworkWithMostOfASiteGives() {
        for (int i = 0; i < NETWORK; i++) {
            assertNotNull(enter("10.0.0.66"));
        }
        for (int i = 0; i < LIMIT - NETWORK; i++) {
            assertNotNull(enter("10.0.0." + (100 + i)));
        }
        for (int i = 1; i < NETWORK; i++) {
            assertNotNull(enter("10.0." + i + ".1"));
        }
        assertEquals(Collections.nCopies(NETWORK - 1, "10.0.0.66"), gaveUp);
    }

    @Test
    public void whereAllOfASiteAreAtWorkTheNextOneGives() {
        for (int i = 0; i < LIMIT / 2 + 1; i++) {
            assertNotNull(places.enter(address("10.0.0." + i), () -> false));
        }
        for (int i = 0; i < LIMIT / 2 - 1; i++) {
            assertNotNull(enter("10.0.1." + i));
        }
        assertNotNull(enter("10.0.2.1"));
        assertEquals(List.of("10.0.1.14"), gaveUp);
    }

    @Test
    public void onceOneIsFreeAnyoneCanHaveIt() {
        var one = enter("10.0.9.1");
        for (int i = 1; i < LIMIT; i++) {
            enter("10.0.0." + i);
        }
        assertNull(enter("10.0.0.99"));
        places.leave(one);
        assertNotNull(enter("10.0.0.99"));
        assertEquals(List.of(), gaveUp);
    }

    @Test
    public void whoeverGaveItsPlaceUpDoesNotGiveBackAnother() {
        for (int i = 1; i < LIMIT; i++) {
            enter("10.0.0." + i);
        }
        var first = enter("10.0.0.200");
        enter("10.0.1.1");
        assertEquals(List.of("10.0.0.200"), gaveUp);
        places.leave(first);
        assertNull(enter("10.0.0.201"), "there was no place free");
    }

    @Test
    public void networksAndSites() {
        assertEquals(network("2001:db8:0:1::1"), network("2001:db8:0:1:ffff::2"));
        assertNotEquals(network("2001:db8:0:1::1"), network("2001:db8:0:2::1"));
        assertNotEquals(network("10.0.0.1"), network("10.0.0.2"));
        assertEquals(Places.site(address("2001:db8:0:1::1")), Places.site(address("2001:db8:0:2::1")));
        assertNotEquals(Places.site(address("2001:db8:0:1::1")), Places.site(address("2001:db8:1:1::1")));
        assertEquals(Places.site(address("10.0.0.1")), Places.site(address("10.0.0.2")));
        assertNotEquals(Places.site(address("10.0.0.1")), Places.site(address("10.0.1.1")));
    }

    private static InetSocketAddress address(String address) {
        try {
            return new InetSocketAddress(InetAddress.getByName(address), 1);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private Place enter(String address) {
        return places.enter(address(address), () -> gaveUp.add(address));
    }

    /** One for each network of the site */
    private void fill(String site) {
        for (int i = 0; i < LIMIT; i++) {
            assertNotNull(enter(site.contains("%s") ? site.formatted(i) : site + i));
        }
    }

    private static Object network(String address) {
        return Places.network(address(address));
    }

    private static class Held {
        private final int     site;
        private final boolean waits;
        private       Place   place;

        private Held(int site, boolean waits) {
            this.site = site;
            this.waits = waits;
        }
    }
}

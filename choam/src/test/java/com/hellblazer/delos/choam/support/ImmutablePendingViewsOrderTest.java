/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pending views are ordered by their announcement: a view carries no sequence of its own. {@code last()} and
 * {@code advance()} mean the newest, and a member's view proposal lists them oldest first, which the view vote relies
 * on.
 * <p>
 * Enough views are used that an unordered map cannot answer the announcement order by chance.
 *
 * @author hal.hildebrand
 */
public class ImmutablePendingViewsOrderTest {
    private static final int VIEWS = 32;

    private final Context<Member> context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                                      IntStream.range(0, 4)
                                                                               .mapToObj(i -> (Member) new MockMember(
                                                                               diadem("member " + i)))
                                                                               .toList(), 3);
    private final List<Digest>    diadems = IntStream.range(0, VIEWS).mapToObj(i -> diadem("view " + i)).toList();

    @Test
    public void lastIsTheNewestView() {
        var views = ImmutablePendingViews.EMPTY;
        for (var diadem : diadems) {
            views = views.add(diadem, context);
            assertEquals(diadem, views.last().diadem(), "after " + views.size() + " views");
        }
    }

    @Test
    public void advanceKeepsTheNewestView() {
        var views = all().advance();

        assertEquals(1, views.size());
        assertEquals(diadems.getLast(), views.last().diadem());
    }

    @Test
    public void viewsAreProposedOldestFirst() {
        assertEquals(diadems, proposed(all()));
    }

    /** The membership of an earlier view can return, as when a member leaves and rejoins: the diadem is the same */
    @Test
    public void aViewAnnouncedAgainIsTheNewest() {
        var a = diadems.get(0);
        var b = diadems.get(1);
        var views = ImmutablePendingViews.EMPTY.add(a, context).add(b, context).add(a, context);

        assertEquals(a, views.last().diadem());
        assertEquals(List.of(b, a), proposed(views));
        assertEquals(a, views.advance().last().diadem());
    }

    /** As while no next committee can be formed, however long that takes */
    @Test
    public void onlyTheNewestAreKept() {
        var views = ImmutablePendingViews.EMPTY;
        var announced = new ArrayList<Digest>();
        for (int i = 0; i < 3 * ImmutablePendingViews.MAX_VIEWS; i++) {
            announced.add(diadem("one of many " + i));
            views = views.add(announced.getLast(), context);
        }
        var newest = announced.subList(announced.size() - ImmutablePendingViews.MAX_VIEWS, announced.size());
        assertEquals(newest, proposed(views));

        // one that is there already takes no other's place
        views = views.add(newest.getFirst(), context);
        assertEquals(ImmutablePendingViews.MAX_VIEWS, views.size());
        assertEquals(newest.getFirst(), views.last().diadem());
    }

    /** Many members can go, one after the other, and those that are left need one with enough of them */
    @Test
    public void whatHasNoCommitteeGoesFirst() {
        var gone = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, List.of(), 2);
        var views = ImmutablePendingViews.EMPTY.add(diadem("fit"), context);
        for (int i = 0; i < 2 * ImmutablePendingViews.MAX_VIEWS; i++) {
            views = views.add(diadem("without members " + i), gone);
        }
        assertEquals(ImmutablePendingViews.MAX_VIEWS, views.size());
        assertNotNull(views.get(diadem("fit")));
        assertEquals(diadem("without members " + (2 * ImmutablePendingViews.MAX_VIEWS - 1)), views.last().diadem());
    }

    private ImmutablePendingViews all() {
        var views = ImmutablePendingViews.EMPTY;
        for (var diadem : diadems) {
            views = views.add(diadem, context);
        }
        return views;
    }

    private Digest diadem(String name) {
        return DigestAlgorithm.DEFAULT.digest(name);
    }

    private List<Digest> proposed(ImmutablePendingViews views) {
        return new ArrayList<>(views.getViews(diadem("assembly"))
                                    .getViewsList()
                                    .stream()
                                    .map(v -> Digest.from(v.getDiadem()))
                                    .toList());
    }
}

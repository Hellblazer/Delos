/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.db;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.hellblazer.delos.stereotomy.schema.tables.Identifier.IDENTIFIER;
import static com.hellblazer.delos.utils.Utils.b64;

/**
 * @author hal.hildebrand
 */
public class UniKERLDirect extends UniKERL {

    public UniKERLDirect(Connection connection, DigestAlgorithm digestAlgorithm) {
        super(connection, digestAlgorithm);
    }

    public UniKERLDirect(Connection connection, DigestAlgorithm digestAlgorithm, Delegations delegations) {
        super(connection, digestAlgorithm, delegations);
    }

    @Override
    public KeyState append(KeyEvent event) {
        return dsl.transactionResult(ctx -> append(DSL.using(ctx), event));
    }

    @Override
    public Void append(List<AttachmentEvent> events) {
        append(Collections.emptyList(), events);
        return null;
    }

    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        return dsl.transactionResult(ctx -> append(DSL.using(ctx), events, attachments));
    }

    @Override
    public Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> validations) {
        dsl.transaction(ctx -> appendValidations(DSL.using(ctx), this, coordinates, validations));
        return null;
    }

    /** Within the transaction of the context, which is that of its caller */
    KeyState append(DSLContext context, KeyEvent event) {
        // Appends to one identifier are serialized, so that the state an event was checked against is still current
        // when the event is written
        lock(context, b64(event.getIdentifier().toIdent()), digestAlgorithm);
        var stored = processor.admit(event);
        if (stored.isPresent()) {
            return stored.get();
        }
        KeyState newState = processor.process(event);
        if (event instanceof DelegatedRotationEvent) {
            replace(context, event, digestAlgorithm); // it was admitted in the place of another
        }
        append(context, event, newState, digestAlgorithm);
        return newState;
    }

    /** Within the transaction of the context, which is that of its caller */
    List<KeyState> append(DSLContext context, List<KeyEvent> events, List<AttachmentEvent> attachments) {
        List<KeyState> states = new ArrayList<>();
        // In one order, so that two batches over the same identifiers do not wait for each other
        Stream.concat(events.stream().map(KeyEvent::getIdentifier),
                      attachments.stream().map(a -> a.coordinates().getIdentifier()))
              .map(i -> b64(i.toIdent()))
              .distinct()
              .sorted()
              .forEach(prefix -> lock(context, prefix, digestAlgorithm));
        while (states.size() < events.size()) {
            var left = events.subList(states.size(), events.size());
            var run = KeyEventProcessor.run(left);
            var recovered = processor.recovery(run, left.subList(run.size(), left.size()));
            if (recovered.isEmpty()) {
                run.forEach(event -> states.add(append(context, event)));
            }
            for (var r : recovered) {
                replace(context, r.event(), digestAlgorithm);
                append(context, r.event(), r.state(), digestAlgorithm);
                states.add(r.state());
            }
        }
        attachments.forEach(attach -> append(context, this, attach));
        return states;
    }

    /** The identifier's own row, which is there before it has a state: two may bring the first event */
    static void lock(DSLContext context, String prefix, DigestAlgorithm algorithm) {
        register(context, prefix, algorithm);
        context.select(IDENTIFIER.ID).from(IDENTIFIER).where(IDENTIFIER.PREFIX.eq(prefix)).forUpdate().fetch();
    }
}

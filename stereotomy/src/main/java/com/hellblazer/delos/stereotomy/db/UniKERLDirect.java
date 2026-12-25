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
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.hellblazer.delos.stereotomy.schema.tables.CurrentKeyState.CURRENT_KEY_STATE;
import static com.hellblazer.delos.stereotomy.schema.tables.Identifier.IDENTIFIER;
import static com.hellblazer.delos.utils.Utils.b64;

/**
 * @author hal.hildebrand
 */
public class UniKERLDirect extends UniKERL {

    public UniKERLDirect(Connection connection, DigestAlgorithm digestAlgorithm) {
        super(connection, digestAlgorithm);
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
        List<KeyState> states = new ArrayList<>();
        dsl.transaction(ctx -> {
            var context = DSL.using(ctx);
            // In one order, so that two batches over the same identifiers do not wait for each other
            Stream.concat(events.stream().map(KeyEvent::getIdentifier),
                          attachments.stream().map(a -> a.coordinates().getIdentifier()))
                  .map(i -> b64(i.toIdent()))
                  .distinct()
                  .sorted()
                  .forEach(prefix -> {
                      register(context, prefix);
                      lock(context, prefix);
                  });
            events.forEach(event -> states.add(append(context, event)));
            attachments.forEach(attach -> append(context, attach));
        });
        return states;
    }

    @Override
    public Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> validations) {
        dsl.transaction(ctx -> appendValidations(DSL.using(ctx), coordinates, validations));
        return null;
    }

    private KeyState append(DSLContext context, KeyEvent event) {
        // Appends to one identifier are serialized, so that the state an event was checked against is still current
        // when the event is written
        lock(context, b64(event.getIdentifier().toIdent()));
        var stored = processor.admit(event);
        if (stored.isPresent()) {
            return stored.get();
        }
        KeyState newState = processor.process(event);
        append(context, event, newState, digestAlgorithm);
        return newState;
    }

    private static void lock(DSLContext context, String prefix) {
        context.select(CURRENT_KEY_STATE.IDENTIFIER)
               .from(CURRENT_KEY_STATE)
               .where(CURRENT_KEY_STATE.IDENTIFIER.eq(
               context.select(IDENTIFIER.ID).from(IDENTIFIER).where(IDENTIFIER.PREFIX.eq(prefix))))
               .forUpdate()
               .fetch();
    }
}

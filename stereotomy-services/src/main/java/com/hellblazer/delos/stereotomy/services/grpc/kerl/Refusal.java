/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc.kerl;

import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.util.function.Supplier;

/**
 * How a log says over gRPC that it refuses an event. After any other failure the event may have been appended, or can
 * be later, so whoever sent it has to try again.
 *
 * @author hal.hildebrand
 */
public final class Refusal {
    private static final Status REFUSED = Status.FAILED_PRECONDITION;

    private Refusal() {
    }

    /** Append at the client */
    static <T> T received(Supplier<T> append) {
        try {
            return append.get();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == REFUSED.getCode()) {
                throw new InvalidKeyEventException(e.getStatus().getDescription(), e);
            }
            throw e;
        }
    }

    /** Append at the server */
    public static <T> T sent(Supplier<T> append) {
        try {
            return append.get();
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
            throw REFUSED.withDescription(e.getMessage()).withCause(e).asRuntimeException();
        }
    }
}

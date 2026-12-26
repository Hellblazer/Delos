/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.ssl;

import java.security.cert.CertificateException;

/**
 * The certificate is signed with the keys that it shows, but these go on from events that are not known here. It cannot
 * be told whether it is good until they are.
 *
 * @author hal.hildebrand
 */
public class UnprovenException extends CertificateException {
    private static final long serialVersionUID = 1L;

    public UnprovenException(String message) {
        super(message);
    }

    /** @return whether something failed for this reason */
    public static boolean isCauseOf(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; failure = failure.getCause(), depth++) {
            if (failure instanceof UnprovenException) {
                return true;
            }
        }
        return false;
    }
}

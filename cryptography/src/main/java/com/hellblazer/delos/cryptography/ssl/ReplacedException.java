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
 * By what the certificate shows, it was signed with keys that have been replaced since. Its owner makes another one after a rotation, and
 * others can hear of the rotation before that is done. Anyone can make a certificate that shows this.
 *
 * @author hal.hildebrand
 */
public class ReplacedException extends CertificateException {
    private static final long serialVersionUID = 1L;

    public ReplacedException(String message) {
        super(message);
    }
}

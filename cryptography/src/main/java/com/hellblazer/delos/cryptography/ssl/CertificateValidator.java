/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.ssl;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * @author hal.hildebrand
 *
 */
public interface CertificateValidator {

    static final CertificateValidator NONE = new CertificateValidator() {

        @Override
        public void validateClient(X509Certificate[] chain) throws CertificateException {
        }

        @Override
        public void validateServer(X509Certificate[] chain) throws CertificateException {
        }
    };

    void validateClient(X509Certificate[] chain) throws CertificateException;

    void validateServer(X509Certificate[] chain) throws CertificateException;

    /**
     * Asked for each call on a connection, so this has to answer at once
     *
     * @param certificate - of the peer, which was valid when the connection was made
     * @throws CertificateException if it is not any more
     */
    default void validateAgain(X509Certificate certificate) throws CertificateException {
    }
}

/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.ssl;

import java.security.InvalidAlgorithmParameterException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.UnrecoverableKeyException;
import java.security.cert.X509Certificate;
import java.util.function.Supplier;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactorySpi;
import javax.net.ssl.ManagerFactoryParameters;

import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;

public class NodeKeyManagerFactorySpi extends KeyManagerFactorySpi {

    private final Keys keys;

    public NodeKeyManagerFactorySpi(String alias, X509Certificate certificate, PrivateKey privateKey) {
        keys = new Keys(alias, certificate, privateKey);
    }

    public NodeKeyManagerFactorySpi(String alias, Supplier<CertificateWithPrivateKey> certificate) {
        keys = new Keys(alias, certificate);
    }

    @Override
    protected KeyManager[] engineGetKeyManagers() {
        return new KeyManager[] { keys };
    }

    @Override
    protected void engineInit(KeyStore ks, char[] password) throws KeyStoreException, NoSuchAlgorithmException,
                                                            UnrecoverableKeyException {
    }

    @Override
    protected void engineInit(ManagerFactoryParameters spec) throws InvalidAlgorithmParameterException {
    }

}

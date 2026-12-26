/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography.ssl;

import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.function.Supplier;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;

public class Keys extends X509ExtendedKeyManager {
    private final    String                              alias;
    private final    Supplier<CertificateWithPrivateKey> certificate;
    private volatile Held                                held;

    public Keys(String alias, X509Certificate certificate, PrivateKey privateKey) {
        this(alias, always(new CertificateWithPrivateKey(certificate, privateKey)));
    }

    /**
     * @param certificate - asked at each handshake, so it can change while this is in use
     */
    public Keys(String alias, Supplier<CertificateWithPrivateKey> certificate) {
        assert alias != null;
        assert certificate != null;
        this.alias = alias;
        this.certificate = certificate;
    }

    private static Supplier<CertificateWithPrivateKey> always(CertificateWithPrivateKey certificate) {
        assert certificate.getX509Certificate() != null;
        assert certificate.getPrivateKey() != null;
        return () -> certificate;
    }

    /**
     * A handshake asks for an alias, and then for the key and the certificate with it, one by one. So each certificate
     * has its own alias, and the one before is held as well.
     */
    private String choose() {
        return choose(certificate.get()); // this may take a while
    }

    private synchronized String choose(CertificateWithPrivateKey current) {
        if (held == null || held.certificate != current) {
            held = new Held(held == null ? alias : alias + "-" + (held.number + 1), current,
                            held == null ? 0 : held.number + 1, held == null ? null : held.alone());
        }
        return held.alias;
    }

    private CertificateWithPrivateKey find(String alias) {
        var last = held;
        if (last == null) {
            choose();
            last = held;
        }
        for (var at = last; at != null; at = at.before) {
            if (at.alias.equals(alias)) {
                return at.certificate;
            }
        }
        return null;
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] principals, Socket socket) {
        return choose();
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
        return choose();
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        return choose();
    }

    @Override
    public String chooseServerAlias(String s, Principal[] principals, Socket socket) {
        return choose();
    }

    @Override
    public X509Certificate[] getCertificateChain(String s) {
        var found = find(s);
        return found == null ? null : new X509Certificate[] { found.getX509Certificate() };
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] principals) {
        return new String[] { choose() };
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        var found = find(alias);
        return found == null ? null : found.getPrivateKey();
    }

    @Override
    public String[] getServerAliases(String s, Principal[] principals) {
        return new String[] { choose() };
    }

    private record Held(String alias, CertificateWithPrivateKey certificate, long number, Held before) {
        private Held alone() {
            return new Held(alias, certificate, number, null);
        }
    }
}

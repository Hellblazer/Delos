/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.membership;

import static com.hellblazer.delos.cryptography.QualifiedBase64.digest;
import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Map;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Verifier;

/**
 * @author hal.hildebrand
 *
 */
public interface Member extends Comparable<Member>, Verifier {

    static Digest getMemberIdentifier(X509Certificate cert) {
        String dn = cert.getSubjectX500Principal().getName();
        Map<String, String> decoded = Util.decodeDN(dn);
        String id = decoded.get("UID");
        if (id == null) {
            throw new IllegalArgumentException("Invalid certificate, missing \"UID\" of dn= " + dn);
        }
        return digest(id);
    }

    static PublicKey getSigningKey(X509Certificate cert) {
        String dn = cert.getSubjectX500Principal().getName();
        Map<String, String> decoded = Util.decodeDN(dn);
        String pk = decoded.get("DC");
        if (pk == null) {
            throw new IllegalArgumentException("Invalid certificate, missing \"DC\" of dn= " + dn);
        }
        return publicKey(pk);
    }

    /**
     * @param certificate
     * @return host and port for the member indicated by the certificate
     */
    static InetSocketAddress portsFrom(X509Certificate certificate) {

        String dn = certificate.getSubjectX500Principal().getName();
        Map<String, String> decoded = Util.decodeDN(dn);
        String portString = decoded.get("L");
        if (portString == null) {
            throw new IllegalArgumentException("Invalid certificate, no port encodings in \"L\" of dn= " + dn);
        }
        int port = Integer.parseInt(portString);

        String hostName = decoded.get("CN");
        if (hostName == null) {
            throw new IllegalArgumentException("Invalid certificate, missing \"CN\" of dn= " + dn);
        }
        return new InetSocketAddress(hostName, port);
    }

    @Override
    int compareTo(Member o);

    // The id of a member uniquely identifies it
    @Override
    boolean equals(Object obj);

    /**
     * @return the unique id of this member
     */
    Digest getId();

    @Override
    int hashCode();

    /**
     * @return false if the member made the signature with keys that are not the ones known here, by what the signature
     * says. One that does not verify is then no proof against the member
     */
    default boolean isMadeWithKnownKeys(JohnHancock signature) {
        return true;
    }

    boolean verify(JohnHancock signature, InputStream message);

}

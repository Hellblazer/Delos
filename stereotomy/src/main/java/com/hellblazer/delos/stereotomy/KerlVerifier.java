package com.hellblazer.delos.stereotomy;

import java.util.List;
import java.security.PublicKey;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.joou.ULong;

/**
 * A Verifier that uses the backing Stereotomy for keys used for Signature verification for the Identifier
 *
 * @author hal.hildebrand
 **/
public class KerlVerifier<D extends Identifier> extends KeyStateVerifier<D> {

    private final KERL kerl;

    public KerlVerifier(D identifier, KERL kerl) {
        super(identifier);
        this.kerl = kerl;
    }

    @Override
    public List<PublicKey> getKeys() {
        KeyState current;
        try {
            current = kerl.getKeyState(identifier);
        } catch (RuntimeException e) {
            // a log that does not answer leaves a signature unverified
            current = unverified(e);
        }
        return current == null ? List.of() : current.getKeys();
    }

    @Override
    protected KeyState getKeyState(ULong sequenceNumber) {
        try {
            return kerl.getKeyState(identifier, sequenceNumber);
        } catch (RuntimeException e) {
            return unverified(e);
        }
    }

    private KeyState unverified(RuntimeException failure) {
        if (failure instanceof Unanswered) {
            return null;
        }
        throw failure;
    }
}

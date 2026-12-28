/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.comm;

import com.hellblazer.delos.choam.proto.Uncertified;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.cryptography.Digest;

/**
 * @author hal.hildebrand
 */
public interface BlockCertifierService {

    /** @param from - the member they are from, as its certificate says */
    void certify(Validations signatures, Digest from);

    Validations lacking(Uncertified blocks, Digest from);
}

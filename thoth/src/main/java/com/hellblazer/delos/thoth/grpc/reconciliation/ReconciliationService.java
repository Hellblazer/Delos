/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth.grpc.reconciliation;

import com.google.protobuf.Empty;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Update;
import com.hellblazer.delos.thoth.proto.Updating;
import com.hellblazer.delos.archipelago.Link;

/**
 * @author hal.hildebrand
 */
public interface ReconciliationService extends Link {

    Update reconcile(Holdings holdings);

    Empty update(Updating update);

}

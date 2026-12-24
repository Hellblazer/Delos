/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import io.grpc.StatusRuntimeException;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.OptionalInt;
import java.util.Map;
import java.util.stream.Collectors;

import static io.grpc.Status.INVALID_ARGUMENT;

/**
 * A member of the current committee with block production capabilities.
 * Associates participate in consensus by producing and validating blocks.
 * <p>
 * Extracted from CHOAM.java (Phase 3.2).
 * </p>
 *
 * @author hal.hildebrand
 */
class Associate extends Administration {
    private static final Logger log = LoggerFactory.getLogger(Associate.class);

    private final Producer producer;

    /**
     * Construct an Associate committee member.
     *
     * @param choam      CHOAM coordinator instance
     * @param viewChange the certified block triggering this view change
     * @param validators committee member validators
     * @param seat       the key this member has in the committee, and the log of what it has done there
     * @param lastCheckpoint  the checkpoint before the view
     * @param firstCheckpoint the checkpoint the view began with, if this member has the block already, else null
     */
    Associate(CHOAM choam, HashedCertifiedBlock viewChange, Map<Member, Verifier> validators,
              ConsensusRecords.Seat seat, HashedCertifiedBlock lastCheckpoint, HashedCertifiedBlock firstCheckpoint) {
        super(choam, validators, new Digest(
        viewChange.block.hasGenesis() ? viewChange.block.getGenesis().getInitialView().getId()
                                      : viewChange.block.getReconfigure().getId()));
        var nextView = seat.key();
        // Every seat of the committee, with or without a key: the consensus thresholds are those of the committee's size
        var seats = seatsOf(choam.params().context(), viewChange, validators);
        var context = new StaticContext<Member>(viewId, choam.params().context().getProbabilityByzantine(), 3, seats,
                                                choam.params().context().getEpsilon(), seats.size());
        log.trace("Using consensus key: {} sig: {} for view: {} on: {}",
                  choam.params().digestAlgorithm().digest(nextView.consensusKeyPair().getPublic().getEncoded()),
                  choam.params().digestAlgorithm().digest(nextView.member().getSignature().toByteString()), viewId,
                  choam.params().member().getId());
        Signer signer = new SignerImpl(nextView.consensusKeyPair().getPrivate(), ULong.MIN);
        var pv = choam.pendingViews();
        producer = new Producer(choam.viewStateHolder().getNextViewId(),
                                new ViewContext(context, choam.params(), pv, signer, validators, choam.constructBlock()),
                                viewChange, lastCheckpoint, choam.getLabel(), choam.getScheduler(), choam::isValid,
                                seat.journal(), firstCheckpoint, choam.blockChainState().getHead().height());
        producer.start();
    }

    private static List<Member> seatsOf(Context<Member> context, HashedCertifiedBlock viewChange,
                                        Map<Member, Verifier> validators) {
        var reconfigure = viewChange.block.hasGenesis() ? viewChange.block.getGenesis().getInitialView()
                                                        : viewChange.block.getReconfigure();
        var keyed = validators.keySet().stream().collect(Collectors.toMap(Member::getId, m -> m));
        return reconfigure.getJoinsList()
                          .stream()
                          .map(j -> Digest.from(j.getMember().getVm().getId()))
                          .map(id -> {
                              var member = keyed.containsKey(id) ? keyed.get(id) : context.getMember(id);
                              return member != null ? member : new MockMember(id);
                          })
                          .toList();
    }

    @Override
    public OptionalInt halted() {
        return producer.halted();
    }

    @Override
    public void complete() {
        producer.stop();
    }

    @Override
    public void join(SignedViewMember nextView, Digest from) {
        if (!from.equals(Digest.from(nextView.getVm().getId()))) {
            log.trace("Join from: {} does not match {} from join: {} diadem: {} on: {}", from,
                      Digest.from(nextView.getVm().getId()), Digest.from(nextView.getVm().getView()),
                      Digest.from(nextView.getVm().getDiadem()), choam.params().member().getId());
            throw new StatusRuntimeException(INVALID_ARGUMENT);
        }
        producer.join(nextView);
    }

    @Override
    public SubmitResult submit(Transaction request) {
        return producer.submit(request);
    }
}

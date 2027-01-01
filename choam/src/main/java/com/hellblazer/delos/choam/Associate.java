/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Reconfigure;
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
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.OptionalInt;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.grpc.Status.FAILED_PRECONDITION;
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
     * @param firstCheckpoint gives the checkpoint the view began with, null while this member does not have the block
     */
    Associate(CHOAM choam, HashedCertifiedBlock viewChange, Map<Member, Verifier> validators,
              ConsensusRecords.Seat seat, HashedCertifiedBlock lastCheckpoint,
              Supplier<HashedCertifiedBlock> firstCheckpoint) {
        super(choam, validators, viewOf(viewChange).getJoinsCount(), new Digest(viewOf(viewChange).getId()));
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
        var view = new ViewContext(context, choam.params(), pv, signer, validators, choam.constructBlock(viewChange),
                                   choam::hasKnown);
        var values = ValueKeys.values(viewChange, view.roster(),
                                      choam.params().member().getId(), nextView.valueKeyPair(),
                                      choam.params().digestAlgorithm());
        producer = new Producer(choam.viewStateHolder().getNextViewId(),
                                view,
                                viewChange, lastCheckpoint, choam.getLabel(), choam.getScheduler(), choam::isValid,
                                seat.journal(), firstCheckpoint, choam.blockChainState().getHead().height(), values);
        producer.start();
        keepKeys(choam::knownMembers);
    }

    /** Look up the keys of the members on a thread of its own, since this one is that which applies the blocks */
    private void keepKeys(Supplier<Stream<Member>> members) {
        Threads.start(choam.getScheduler(), Utils.wrapped(() -> producer.knows(members.get()), log));
    }

    @Override
    public void nextView(Digest diadem, Context<Member> pendingView) {
        super.nextView(diadem, pendingView);
        producer.viewChanged();
        keepKeys(pendingView::allMembers);
    }

    static Reconfigure viewOf(HashedCertifiedBlock viewChange) {
        return viewChange.block.hasGenesis() ? viewChange.block.getGenesis().getInitialView()
                                             : viewChange.block.getReconfigure();
    }

    private static List<Member> seatsOf(Context<Member> context, HashedCertifiedBlock viewChange,
                                        Map<Member, Verifier> validators) {
        var keyed = validators.keySet().stream().collect(Collectors.toMap(Member::getId, m -> m));
        return viewOf(viewChange).getJoinsList()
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
        if (!producer.join(nextView)) {
            log.debug("Cannot verify the join from: {} on: {}", from, choam.params().member().getId());
            throw new StatusRuntimeException(FAILED_PRECONDITION); // it asks again, and may be known by then
        }
    }

    @Override
    public SubmitResult submit(Transaction request) {
        return producer.submit(request);
    }
}

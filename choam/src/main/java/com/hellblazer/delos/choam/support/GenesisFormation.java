/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.GenesisAssembly;
import com.hellblazer.delos.choam.GenesisContext;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import org.joou.ULong;
import org.slf4j.Logger;

import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Genesis formation committee for bootstrapping the CHOAM consensus
 *
 * @author hal.hildebrand
 */
public class GenesisFormation implements Committee {
    private final GenesisAssembly  assembly;
    private final CHOAM            choam;
    private final Context<Member>  formation;
    private final Logger           log;
    // what this member goes over to if another founder has, guarded by this
    private       GenesisFormation successor;

    public GenesisFormation(CHOAM choam, Logger log) {
        this.choam = choam;
        this.log = log;
        var params = choam.params();
        formation = Committee.viewFor(params.genesisViewId(), params.context());
        if (formation.isMember(params.member()) && params.generateGenesis()) {
            final var c = choam.getNextView();
            log.trace("Using genesis consensus key: {} sig: {} on: {}",
                      params.digestAlgorithm().digest(c.consensusKeyPair().getPublic().getEncoded()),
                      params.digestAlgorithm().digest(c.member().getSignature().toByteString()),
                      params.member().getId());
            // During Genesis, use member identity key for signing to match GenesisContext.verifiersByPid()
            // which returns member identity verifiers. Consensus keys aren't exchanged until Join messages
            // are processed after Genesis consensus completes.
            // Cache the signer to avoid repeated KERL/keystore lookups on every sign() operation during Genesis.
            // ControlledIdentifierMember.sign() calls identifier.getSigner() which does expensive lookups each time.
            // By caching the Signer here, Genesis signatures use the cached instance avoiding the overhead.
            Signer genesisSigner = ((ControlledIdentifierMember) params.member()).getIdentifier().getSigner();
            if (genesisSigner == null) {
                throw new IllegalStateException(
                "Cannot obtain signer for Genesis from member: " + params.member().getId());
            }
            log.trace("Cached Genesis signer: {} for member: {} on: {}", genesisSigner.getClass().getSimpleName(),
                      params.member().getId(), params.member().getId());
            var supp = choam.pendingViews();
            var vc = new GenesisContext(formation, supp, params, genesisSigner, choam.constructBlock());
            var inView = ViewMember.newBuilder(c.member()).setView(params.genesisViewId().toDigeste()).build();
            var svm = SignedViewMember.newBuilder()
                                      .setVm(inView)
                                      .setSignature(params.member().sign(inView.toByteString()).toSig())
                                      .build();
            assembly = new GenesisAssembly(vc, choam.getComm(), svm, choam.getLabel(), choam.getScheduler());
            log.info("Setting next view id to genesis: {} on: {}", params.genesisViewId(), params.member().getId());
            choam.setNextViewId(params.genesisViewId());
        } else {
            log.trace("No formation on: {}", params.member().getId());
            assembly = null;
        }
    }

    private static Set<Digest> idsOf(Context<Member> context) {
        return context.getAllMembers().stream().map(Member::getId).collect(Collectors.toSet());
    }

    @Override
    public void accept(HashedCertifiedBlock hb) {
        assert hb.height().equals(ULong.valueOf(0));
        choam.acceptGenesis(hb);
    }

    @Override
    public OptionalInt halted() {
        return assembly == null ? OptionalInt.empty() : assembly.halted();
    }

    @Override
    public void complete() {
        await(null);
        if (assembly != null) {
            assembly.stop();
        }
    }

    /**
     * @param without whether another founder has gone or given it up
     * @return false if this member stays with the genesis of this formation
     * @see GenesisAssembly#giveUp(boolean)
     */
    public boolean giveUp(boolean without) {
        return assembly == null || assembly.giveUp(without);
    }

    public boolean hasCertified() {
        return assembly != null && assembly.hasCertified();
    }

    /** Whether one of the founders is no longer in the context */
    public boolean lacksAFounder() {
        return formation.allMembers().anyMatch(m -> choam.params().context().getMember(m.getId()) == null);
    }

    /**
     * Stay with this formation, and listen for the other founders of it in the next. One that is there has given this up,
     * so that no genesis can come of it, and this member goes over too unless it has certified this one
     *
     * @param next the formation of the present founders, null for none
     */
    public synchronized void await(GenesisFormation next) {
        if (successor != null) {
            successor.assembly.stop();
        }
        successor = next;
        if (next != null) {
            next.assembly.listen(founder -> {
                if (formation.getMember(founder) != null) {
                    Thread.ofVirtual().start(() -> follow(founder, next));
                }
            });
        }
    }

    private void follow(Digest founder, GenesisFormation next) {
        synchronized (this) {
            if (successor != next || !giveUp(true)) {
                return;
            }
            successor = null;
        }
        log.info("Founder: {} forms the genesis with others, following on: {}", founder,
                 choam.params().member().getId());
        choam.replace(this, next);
    }

    @Override
    public boolean isMember() {
        return formation.isMember(choam.params().member());
    }

    @Override
    public Logger log() {
        return log;
    }

    @Override
    public void nextView(Digest diadem, Context<Member> pendingView) {
        choam.params().context().setContext(pendingView);
        choam.addPendingView(diadem, pendingView);
        var founders = founders();
        if (founders.equals(idsOf(formation))) {
            log.info("Going on with the formation in the new view, size: {} on: {}", pendingView.size(),
                     choam.params().member().getId());
            await(null);
            return;
        }
        // The other founders see the same new view, and form the genesis with the same others
        log.info("The founders are now: {} forming anew in the new view, size: {} on: {}", founders,
                 pendingView.size(), choam.params().member().getId());
        choam.formAnew(this);
    }

    @Override
    public Parameters params() {
        return choam.params();
    }

    @Override
    public void regenerate() {
        // The view may have changed after this was made, and before it could be replaced
        if (!founders().equals(idsOf(formation)) && choam.formAnew(this)) {
            return;
        }
        if (assembly != null) {
            assembly.start();
        }
    }

    private Set<Digest> founders() {
        return idsOf(Committee.viewFor(choam.params().genesisViewId(), choam.params().context()));
    }

    /**
     * Nothing vouches for the block but its certifications, so it may not name a smaller committee than this one, and all
     * of its founders must have certified it, as far as this member knows them. With fewer, others of them may be forming
     * another genesis.
     */
    @Override
    public boolean validate(HashedCertifiedBlock hb) {
        var block = hb.block;
        if (!block.hasGenesis()) {
            log.debug("Invalid genesis block: {} on: {}", hb.hash, choam.params().member().getId());
            return false;
        }
        var seats = block.getGenesis().getInitialView().getJoinsCount();
        if (seats < formation.size()) {
            log.warn("Genesis: {} of: {} seats, there should be: {} on: {}", hb.hash, seats, formation.size(),
                     choam.params().member().getId());
            return false;
        }
        return validateRegeneration(hb, true);
    }
}

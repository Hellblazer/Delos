/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import org.joou.ULong;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static com.hellblazer.delos.cryptography.SigningThreshold.unweighted;

/**
 * An owner and a thief take random turns at one key log. Prints for each run what they did, whether the log took it, and
 * the log at the end. w, r: the owner writes, rotates. s: the thief takes the current key. W, R: the thief writes, rotates.
 */
void main() throws Exception {
    var algorithm = DigestAlgorithm.DEFAULT;
    var turns = new Random(666);
    var entropy = SecureRandom.getInstance("SHA1PRNG");
    entropy.setSeed(new byte[] { 6, 6, 6 });
    var factory = new ProtobufEventFactory();
    for (int run = 0; run < 400; run++) {
        var keys = new MemKeyStore();
        var log = new MemKERL(algorithm);
        var owner = new StereotomyImpl(keys, log, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        KeyPair stolen = null;
        var thiefs = new HashSet<Object>();
        var line = new StringBuilder();
        for (int turn = 0; turn < 12; turn++) {
            var what = "wrsWR".charAt(turns.nextInt(5));
            if (stolen == null && (what == 'W' || what == 'R')) {
                what = 's';
            }
            var taken = true;
            try {
                var head = log.getKeyState(identifier);
                switch (what) {
                case 'w' -> owner.seal(InteractionSpecification.newBuilder());
                case 'r' -> owner.rotate();
                case 's' -> stolen = keys.getKey(KeyCoordinates.of(
                (EstablishmentEvent) log.getKeyEvent(head.getLastEstablishmentEvent()), 0)).orElseThrow();
                case 'W' -> {
                    var event = factory.interaction(InteractionSpecification.newBuilder()
                                                                            .setPriorEventDigest(head.getDigest())
                                                                            .setLastEvent(head.getCoordinates())
                                                                            .setIdentifier(identifier)
                                                                            .addAllSeals(List.of(EventSeal.construct(
                                                                            identifier, algorithm.digest("thief " + turn), 0)))
                                                                            .setSigner(new SignerImpl(stolen.getPrivate(),
                                                                                                      ULong.MIN))
                                                                            .build());
                    log.append(event);
                    thiefs.add(event.hash(algorithm));
                }
                default -> {
                    // to a key of the thief's own, or to the stolen one again
                    var next = turns.nextBoolean() ? stolen : SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
                    log.append(factory.rotation(RotationSpecification.newBuilder()
                                                                     .setSigningThreshold(unweighted(1))
                                                                     .setIdentifier(identifier)
                                                                     .setDigestAlgorithm(algorithm)
                                                                     .setCurrentCoords(head.getCoordinates())
                                                                     .setCurrentDigest(head.getDigest())
                                                                     .setKey(next.getPublic())
                                                                     .setNextKeys(List.of(next.getPublic()))
                                                                     .setSigner(new SignerImpl(next.getPrivate(), ULong.MIN))
                                                                     .build(), false));
                }
                }
            } catch (InvalidKeyEventException | UnmetSigningThresholdException e) {
                taken = false;
            }
            line.append(what).append(taken ? '+' : '-');
        }
        line.append(' ');
        for (var entry : log.kerl(identifier)) {
            var event = entry.event();
            line.append(event instanceof InceptionEvent ? 'i' : !(event instanceof InteractionEvent) ? 'r'
                                                      : thiefs.contains(event.hash(algorithm)) ? 'W' : 'w');
        }
        IO.println(line);
    }
}

// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The admission of a new member: who endorses the nonce, who validates the credentials, and when it is refused. The
// quorums are those of Gorgoneion and CredentialValidator.
import {bftSubset, digestOf, ringsOf} from './selection.js';
import {CONTEXT, MEMBERS} from './members.js';
import {quorum, RINGS} from './replicas.js';
import {exchangeFigure} from './exchange.js';

export const TEN = MEMBERS.slice(0, 10), APPLICANT = 'Kim';
export const VALIDATORS = bftSubset(CONTEXT, ringsOf(CONTEXT, TEN, RINGS), digestOf(APPLICANT)).map(p => p.chosen);
export const CONTACT = TEN.find(m => !VALIDATORS.includes(m));

/** stopped: Set of validators that do not answer. what: 'first', 'late' or 'again' */
export function admission({stopped, what}) {
    const up = VALIDATORS.map(m => !stopped.has(m)), n = up.filter(Boolean).length, needed = quorum(TEN.length), enough = n >= needed;
    const lanes = [{name: APPLICANT}, {name: CONTACT.name}, ...VALIDATORS.map((m, i) => ({name: m.name, down: !up[i], tone: 'com', act: true}))];
    // The contact asks the validators one after another, in an order that is random for each step, until enough have answered
    const row = (label, tone, kind, turn, own = []) => {
        const marks = [];
        let got = 0;
        for (let k = 0; k < up.length && got < needed; k++) {
            const i = (k + turn) % up.length;
            marks.push([i + 2, up[i] ? kind : 'miss']);
            if (up[i]) got++;
        }
        return {label, tone, arrows: marks.map(([i]) => [1, i]), marks: [...own, ...marks]};
    };
    const rows = [];
    const done = (verdict, bad) => ({lanes, rows, verdict, bad, n, needed});
    if (what !== 'again') {
        rows.push({label: 'Request: key event log', arrows: [[0, 1]]}, {...row(enough ? 'Nonce endorsed by a quorum' : n ? `Nonce endorsed by only ${n}` : 'Nonce not endorsed', 'key', 'dot', 0), bad: !enough});
        if (!enough) return done(`${n ? `Only ${n}` : 'None'} of the ${needed} required endorsements ${n === 1 ? 'was' : 'were'} received. ${APPLICANT} is not admitted and has to apply again.`, true);
        rows.push({label: 'Signed nonce', arrows: [[1, 0]]}, {label: 'Attestation obtained', marks: [[0, 'dot']]});
    }
    rows.push({label: what === 'late' ? 'Credentials, after 40 s' : what === 'again' ? 'Credentials, sent again' : 'Credentials: nonce and attestation', arrows: [[0, 1]]});
    if (what === 'late' || what === 'again') {
        rows.push({label: what === 'late' ? 'Refused: nonce expired' : 'Refused: nonce already used', arrows: [[1, 0]], bad: true});
        return done(what === 'late' ? `${CONTACT.name} refuses the credentials, because the nonce is older than 30 seconds.`
            : `${CONTACT.name} has already accepted credentials with this nonce, and refuses them.`, true);
    }
    rows.push(row('Credentials validated by a quorum', 'key', 'dot', 1), row('Key event log stored', 'write', 'box', 2, [[1, 'box']]), {label: 'Admitted', arrows: [[1, 0]]});
    return done(`${needed} of the 4 validators have endorsed the nonce, and ${needed} have validated the credentials. ${APPLICANT} is admitted.`, false);
}
export function admissionFigure(state, width) {
    const {lanes, rows, verdict} = admission(state);
    return exchangeFigure({lanes, rows, atLeast: 8, label: `The admission of ${APPLICANT}. ${verdict}`}, width);
}

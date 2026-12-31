// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// A key log, with an owner and a thief who take turns at it. The rules are those of KeyEventProcessor and Validator in
// the stereotomy module, for an identifier with one key and no delegator. check/KeyLogVectors.java and check/keylog.mjs
// compare the two.

/** An entry is {kind: 'inception' | 'rotation' | 'interaction', key: the number of the key that signs, thief} */
export const newLog = () => ({entries: [{kind: 'inception', key: 1}], stolen: null, removed: []});

const keyOf = log => log.entries.findLast(e => e.kind !== 'interaction').key;

export const ACTIONS = {
    write(log) {
        if (log.entries.at(-1).thief)
            return [false, 'Rejected: the attacker’s event already occupies this position. The owner must rotate the key.'];
        log.entries.push({kind: 'interaction', key: keyOf(log)});
        return [true, `Accepted: the owner adds event ${log.entries.length - 1}, signed with key ${keyOf(log)}.`];
    },
    rotate(log) {
        const key = keyOf(log) + 1, last = log.entries.findLastIndex(e => !e.thief);
        log.removed = log.entries.splice(last + 1);
        log.entries.push({kind: 'rotation', key});
        const gone = log.removed.length;
        return [true, `Accepted: key ${key} matches the digest in the log and is now the current key. Key ${key - 1} is retired.`
            + (gone ? ` ${gone === 1 ? 'The attacker’s event is' : `The attacker’s ${gone} events are`} removed.` : '')];
    },
    steal(log) {
        const had = log.stolen === keyOf(log);
        log.stolen = keyOf(log);
        return [true, `The attacker ${had ? 'already ' : ''}has the current key, key ${log.stolen}, but not the next key.`];
    },
    thiefWrites(log) {
        if (log.stolen !== keyOf(log))
            return [false, `Rejected: key ${log.stolen} is retired. New events must be signed with key ${keyOf(log)}.`];
        log.entries.push({kind: 'interaction', key: log.stolen, thief: true});
        return [true, `Accepted: the event has a valid signature from key ${log.stolen}. It cannot be distinguished from an event of the owner.`];
    },
    thiefRotates(log) {
        return [false, `Rejected: the attacker does not have key ${keyOf(log) + 1}, and no other key matches the digest in the log.`];
    },
};

/** @return whether the log took it, and what there is to say */
export function act(log, action) {
    log.removed = [];
    return ACTIONS[action](log);
}

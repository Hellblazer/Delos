// Copyright (c) 2026, Hal Hildebrand.
// All rights reserved.
// GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The selection rule of Delos, after Context.java, StaticContext.java, Util.java (memberships) and Digest.java
// (cryptography). check/SelectionVectors.java and check/selection.mjs compare the two.

const MASK = (1n << 64n) - 1n;
const IV = [0x6a09e667f3bcc908n, 0xbb67ae8584caa73bn, 0x3c6ef372fe94f82bn, 0xa54ff53a5f1d36f1n,
            0x510e527fade682d1n, 0x9b05688c2b3e6c1fn, 0x1f83d9abfb41bd6bn, 0x5be0cd19137e2179n];
const SIGMA = [
    [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15],
    [14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3],
    [11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4],
    [7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8],
    [9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13],
    [2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9],
    [12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11],
    [13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10],
    [6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5],
    [10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0]];

/** BLAKE2b-256 of at most 128 bytes, which is all that a place on a ring needs. */
export function blake2b256(bytes) {
    if (bytes.length > 128) throw new RangeError('one block only');
    const block = new DataView(new ArrayBuffer(128));
    bytes.forEach((b, i) => block.setUint8(i, b));
    const m = Array.from({length: 16}, (_, i) => block.getBigUint64(i * 8, true));
    const h = IV.slice();
    h[0] ^= 0x01010020n;
    const v = [...h, ...IV];
    v[12] ^= BigInt(bytes.length);
    v[14] ^= MASK;
    const rotr = (x, n) => (x >> n) | ((x << (64n - n)) & MASK);
    const mix = (a, b, c, d, x, y) => {
        v[a] = (v[a] + v[b] + x) & MASK;
        v[d] = rotr(v[d] ^ v[a], 32n);
        v[c] = (v[c] + v[d]) & MASK;
        v[b] = rotr(v[b] ^ v[c], 24n);
        v[a] = (v[a] + v[b] + y) & MASK;
        v[d] = rotr(v[d] ^ v[a], 16n);
        v[c] = (v[c] + v[d]) & MASK;
        v[b] = rotr(v[b] ^ v[c], 63n);
    };
    for (let r = 0; r < 12; r++) {
        const s = SIGMA[r % 10];
        mix(0, 4, 8, 12, m[s[0]], m[s[1]]);
        mix(1, 5, 9, 13, m[s[2]], m[s[3]]);
        mix(2, 6, 10, 14, m[s[4]], m[s[5]]);
        mix(3, 7, 11, 15, m[s[6]], m[s[7]]);
        mix(0, 5, 10, 15, m[s[8]], m[s[9]]);
        mix(1, 6, 11, 12, m[s[10]], m[s[11]]);
        mix(2, 7, 8, 13, m[s[12]], m[s[13]]);
        mix(3, 4, 9, 14, m[s[14]], m[s[15]]);
    }
    const out = new DataView(new ArrayBuffer(32));
    for (let i = 0; i < 4; i++) out.setBigUint64(i * 8, h[i] ^ v[i] ^ v[i + 8], true);
    return new Uint8Array(out.buffer);
}

export const digestOf = text => blake2b256(new TextEncoder().encode(text));
export const hex = bytes => Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');

/** Context.hashFor: the place of a digest on a ring is the digest of context, ring and digest. */
export function hashFor(context, ring, digest) {
    const b = new Uint8Array(68);
    b.set(context, 0);
    new DataView(b.buffer).setInt32(32, ring);
    b.set(digest, 36);
    return blake2b256(b);
}

/** Digest.compareTo, for two digests of the same algorithm. */
export function compare(a, b) {
    for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return a[i] - b[i];
    return 0;
}

/** Where a place lies on the ring, from 0 to 1. For drawing only. */
export const fraction = place => new DataView(place.buffer).getUint32(0) / 2 ** 32;

/** Util.binomialc: the chance of at most k of n, each with probability p. */
function binomialc(k, n, p) {
    if (p === 0) return 1;
    if (p === 1) return k >= n ? 1 : 0;
    const r = Math.log(p / (1 - p));
    let prob = n * Math.log(1 - p), cum = Math.exp(prob);
    for (let i = 1; i <= Math.min(k, n); i++) {
        prob += r + Math.log((n + 1) / i - 1);
        cum += Math.exp(prob);
    }
    return cum;
}

/** Context.minMajority: how many faulty members of a subset to bear. */
export function tolerance(members, pByz = 0.1, bias = 3, epsilon = 0.99999) {
    const cardinality = Math.max(bias + 1, members), most = Math.floor((cardinality - 1) / bias);
    for (let t = 1; t <= most; t++) if (epsilon / cardinality >= 1 - binomialc(t, bias * t + 1, pByz)) return t;
    return most;
}

export const ringsFor = (members, pByz, bias = 3) => tolerance(members, pByz, bias) * bias + 1;

/** The rings of a context: on each, the members {id, ...} in the order of their places. */
export function ringsOf(context, members, count) {
    return Array.from({length: count}, (_, ring) =>
        members.map(member => ({member, place: hashFor(context, ring, member.id)}))
               .sort((a, b) => compare(a.place, b.place)));
}

/**
 * Context.bftSubset: ring by ring, the first member after the place of the digest that is not chosen yet.
 * Answers for each ring the place of the digest, the members passed over, and the one chosen, if any.
 */
export function bftSubset(context, rings, digest) {
    const chosen = new Set();
    return rings.map((ring, r) => {
        const place = hashFor(context, r, digest);
        const start = ring.findIndex(e => compare(e.place, place) > 0);
        const passed = [];
        for (let i = 0; i < ring.length; i++) {
            const {member, place: at} = ring[((start < 0 ? 0 : start) + i) % ring.length];
            if (compare(at, place) === 0) break; // the digest is the id of this member, which is never its own successor
            if (chosen.has(member)) {
                passed.push(member);
            } else {
                chosen.add(member);
                return {ring: r, place, passed, chosen: member};
            }
        }
        return {ring: r, place, passed, chosen: null};
    });
}

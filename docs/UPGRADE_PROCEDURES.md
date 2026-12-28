# Changing the Version

There is no rolling upgrade. Versions are not compatible with each other unless their release notes say so, and nothing
moves a chain or a key log from one format to another. The usual way is to stop all members, install the new build on all
of them, and start with empty stores. The data is then gone.

## All members together

**All members of a group change over together.** Besides the header of a block, these are decided differently than in earlier builds, so members of both kinds would disagree:

- which members a context selects for a digest, and so the seats of committees and the holders of keys in the DHTs (ADR-0017)
- the digest of a key event, so key logs stored by earlier builds are not valid (ADR-0018)
- the bytes that votes in Ethereal sign, and the quorum in committees of five members and more (ADR-0015)

**Builds before and after commit 70bc6b4f** ("Order each Ethereal unit in one timing round only"). They
order Ethereal units differently.
- Do not run them in one committee. In tests with 4 members, a committee with members of both builds stopped committing
  in 6 of 12 runs, and did not recover within the 90 seconds of the run. The members never committed different blocks.
- Do not stop all members either. In 8 of 8 tests, a committee restarted on its own stores after a full stop formed a new
  genesis and did not resume its chain.

There is no tested upgrade procedure for an existing chain across this change.

## Forming a new chain

**Forming a new chain needs one build on every founder.** The header of every block names the hash of the whole body and of the kind of body it is, so the certifications cover both. Earlier builds put another hash there. This matters in three cases:

- *A chain that an earlier build made* cannot go on with this one. This build refuses its blocks. Start a new chain, with this build and an empty block store on every member. A member that keeps its old store does not join the new chain: it does not start with a store in the format of an earlier build (`The block store is of format`), and holds on to the genesis block in any other.
- *A new chain* forms only if its founders are named in every founder's configuration, and all of them have the same settings and genesis data, to the byte (ADR-0020). Work the founding out once and give that one to every member, as each member compares its own settings and data with it. A founder with other settings or data logs `Taking no part in founding`, with both digests, and the group waits without a time limit. A founder that was given another founding is named by the others, which log `has another founding`. Correct that founder and restart it. Keep the founding for as long as the group lasts: a newcomer needs the same one, or its digest, though settings and schemas change later. Run the same build on all founders as well. If a few make another block of the same data, the group starts with the block that a quorum certifies, and if there is no quorum it does not start. The others log `certifies another genesis than` and name the founder that differs, and every founder logs `Certifying genesis` with the hash of its own block. A founder certifies one block only for a founding, so after correcting the build name a new founding, with another nonce, and restart all of them.
- *Members of an earlier build that were not founders* may not be stopped from joining a new chain. Many earlier builds do not compare a block with the hash in its header, so they accept the blocks of this build, and also a certified block whose body someone has replaced. Upgrade every member, founder or not.

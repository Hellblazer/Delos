# Recovery

What to do when members or their files are lost. There are no backup tools, and no times or losses that Delos promises.

The other members are the backup of a member: each holds the chain and the state. A copy of a member's files is of little
use, since a member must never start from an older copy of them. An older consensus log does not know the later votes of
the member, and it could contradict them ([ADR-0019](adr/0019-restart-of-a-stopped-cluster.md)). To keep the data for
another purpose, copy it out of the database with SQL.

### S-01: A Member Stops

Start it again on its own files. It verifies its chain, takes its seat again if its committee still serves, and fetches the
blocks it has missed. What to do if some of them are lost depends on which:

- **Its key file is lost, or is an older copy**: do not start it again. Let a new member join in its place, with empty stores
  and an identifier of its own.
- **Its `.votes` file is lost**: start it again without the file. It makes a new one, and its votes on the next view do not
  count until a view lists it anew ([ADR-0023](adr/0023-observers-confirm-the-votes.md), rules 11 to 13). Until then it is a lost
  voter. The group changes its view for that by itself if the voters that are left are enough: three of four, or five of seven.
  A group of three cannot, and one that has lost more voters than that cannot either: see S-03a. So do this with one member at
  a time, and wait for the next view before the next one. If the same member loses the file again soon after, the next view
  can take a long time.
- **Its `.votes` file is an older copy**: remove the copy before you start the member, which is then as if the file was lost.
  With the older copy it could vote again in another way.
- **Its block store, `.consensus` directory or SQL state is lost, or is an older copy**, and the key file is the latest: set
  what is left of these three aside, all of them, and start it again with its own keys and its `.votes` file. If that file is
  lost or an older copy too, do as above. It takes the state of the others, and has a seat again in a later view.
- **It is too far behind**: do the same. The others keep the blocks since their last checkpoint but one, and a member that was
  away for longer may need one that they have dropped. It then logs `Cannot go on from the store`, and
  `CHOAM.behindTheStores()` is not empty. If a member that is down may still have the blocks, start that one first. The signal
  can end for one block and come again.

It may keep its identifier because what it signs in a committee is signed with a key of that view. This key goes with the
`.consensus` directory, so the member has no seat until it is given a new one, and cannot contradict what it said before. This
holds only if all three go together, and if they are never put back. A `Domain` keeps the `.votes` file in its
`checkpointBaseDir`, so leave that directory where it is. A founder that loses its records before the group has its genesis
counts as faulty: if the group then does not start, begin again with another founding ([ADR-0020](adr/0020-named-founders.md)).

Do this with one member at a time, and wait until it has a seat again before you begin with the next. That it has joined and
follows the chain is not enough: it gets its seat with a later view, and then logs `Seated in the committee of view` after this start.
In a group without writes this takes a minute or two at the defaults, as its views are longer then. A quorum
can spare one seat of four, or two of seven. If more are empty, the view cannot end, nobody gets a seat any more, and the
chain stands still for good.

### S-02: All Members Stop

Start all of them on their own files, the block store and the `.consensus` directory beside it. They go on with their
chain if a quorum of the newest committee comes back with its files. A member with its block store in memory cannot do
this.

A group that is stopped within seconds of its first block may not go on. Start it again with empty stores.

### S-03: Too Few Members for a Quorum

Without a quorum of the committee, 3 of 4 or 5 of 7, there are no new blocks. Nothing is lost by that: when enough of them
are back, it goes on. If they are gone for good, see the next section.

### S-03a: A Group That Has Lost Too Many Voters

A Fireflies group changes its view only while enough of the observers of the present view agree, and no other member takes the place of one that is gone. If too few are left, nobody joins or leaves any more. The chain can still make blocks as long as a quorum of its committee runs. Nobody inside the group can tell members that are dead from members that are cut off, so a person has to decide.

**Symptoms**:
- The log says `The view cannot change, for: ... not: [...]` with the ids of the observers that are missing
- The gauge `ff.view.voters.missing` is above 0, if the view was given metrics, and `View.getMissingVoters()` names them
- All members of the side say the same. They do not begin at the same moment, so wait until the others have had time to. If only one goes on saying it, that one is behind or cut off from the others, and the group itself is not stuck

**If the missing members come back** with their `.votes` files, start them, and wait until the log stops saying this. One voter more than can be spared may be lost at once: two of four, three of seven, four of ten. If more were lost, or if those that are missing are gone for good or have lost their `.votes` files, stop all members and start one group by the steps below.

**The rule**: one side at most may run. A member that cannot be reached is not known to be stopped. Go to the machine, or cut its power or network for good. If you cannot, do not go on.

**Steps**:
1. Turn off automatic starting on all machines, also on those that are to go on.
2. Stop all members.
3. Copy each block store together with its `.consensus` directory to a place where no member can start from it. Leave the originals where they are, and the `.votes` file of each member too.
4. Bring the copies of all members that can be reached, on both sides of a cut, to one machine, each in a directory of its own. With the jars of a member on the class path, look at them:
   ```bash
   java -cp "$DELOS_CLASSPATH" com.hellblazer.delos.choam.StoreReport copies/member-*/blocks
   ```
   The report names the newest committee and the seats that these stores can take, and changes nothing. The side that is to go on needs a quorum of that committee among its own members. Count them in this report. A report of the stores of one side alone may be of an older committee, if that side is behind.

   The report looks at the newest block, the genesis and the consensus records. It does not check each block in between or the SQL state, so a member that it counts can still refuse to start.

   If a store cannot be read, a newer committee may be in that one. The members may also have stopped just before the committee was replaced. The next one then needs a quorum of its own, which the stores cannot show.

   Do not make up for missing seats with members that have lost their stores or their `.consensus` directories. They cannot take their seats.
5. Choose one member as the first, and start it with no seeds. Start the others with the first as their only seed. A second member without seeds would be a second group. With the default settings a group needs four members to form. With three, a new fourth has to join at once.
6. Check that all show the same view id and the same number of members. If the first one stops before that, stop all and begin again at 5.
7. Check that new blocks come, and that all members have the same hash at the same height.
8. Give every member other members as its seeds, the first one too. Then turn automatic starting on again, for this side only.
9. Never start a member that was left out again with its old files. Their replacements join as new members, one at a time.

The chosen side may be some blocks behind the other. It then makes the same blocks again, or it stands still, and the chain is not split. This holds if no more members of a committee lie than it tolerates (one of four, two of eight), and if each member starts from its own latest store and `.consensus` directory and never from an older copy.

**If the report says that two stores differ at a block**, more members have lied than the group tolerates, and there are two chains. Stop here, and do not go on with the steps. A person has to compare the two and decide which blocks count. The members that lied have to be kept out by the validation of identities or by the network. They still have their seats, so the rest may be too few for a quorum.

**If no side has a quorum of the newest committee**, the chain cannot go on. A new founding begins another chain (see ADR-0020), and taking the old data over is not supported.

`DomainRestartTest` in `model` (tagged `stress`) goes through steps 2 and 4 to 7 with eight members and their founding committee. `RestartStallTest` in `sql-state` has a side that is one block behind.

### S-03b: A Member That Is Accused Again and Again

A member that cannot be called is accused by those that watch it. If it can still send, it answers each time, and stays in the view. Others wait for its answers, so changes of the view take longer. The chain goes on.

**Symptoms**:
- The log says `Accused and has answered: ... times in a row:` with the id of the member, and `now by:` with its accusers
- The counter `ff.gossip.rebuttals` goes up all the time, if the view was given metrics

**What to do**: Look at the member first. It may be behind a firewall or a wrong address, so that calls to it fail and its own do not. If the accusers are always the same few, look at those. If the member has to go, stop it. The others then drop it by themselves.

If it cannot be stopped, call `View.shun(id)` on all the others. The view drops it once enough of its observers have: 3 of 4, or 5 of 7. That does not keep it out: it can ask to join again.

### S-04: Damaged Files

A database that was not closed in order is set aside, and built again from the last checkpoint or from the first block. If
the block store or the consensus log is damaged, the member cannot take its seat. Treat these files as lost (S-01, the second case).


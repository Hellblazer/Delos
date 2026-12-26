# Do all members install the same view when others join?

Joiners bring a note to the observers of a view, and gossip gives the notes to the other members. The observers vote for a ballot, which names the joiners they know. A member installs a ballot when a majority of the observers voted for it. In [ViewJoins.tla](ViewJoins.tla) it can do so before it has the note of each joiner. A wrong joiner is one whose note names another view, which gossip does not pass on.

**Result.** If a member installs every joiner of the ballot, whether it has the note or not, then all that install a ballot install the same view (OneView), and if one member installs a view, all do (AllFollow).

| Configuration | Changed | Result |
|---|---|---|
| InsAll | one of four observers votes as it likes | OneView holds |
| InsAllWrong | observers take a wrong note | OneView holds |
| InsAllFollow | three observers | AllFollow holds |
| InsHeldWrong | only the joiners whose note is held are installed, and observers take a wrong note | OneView is violated |
| InsRefuse | the same, and observers refuse a wrong note | OneView is violated |
| InsWait | a member waits for all notes of the ballot | OneView holds |
| InsWaitStuck, InsWaitWrong | the same, with a joiner whose note is right, and with a wrong one | AllFollow is violated |
| InsReach | | shows that a view is installed |

Java at `63722c27`: Bring is a join at an observer, Vote is `ViewManagement.initiateViewChange`, and Finish is `View.finalizeViewChange` with `ViewManagement.install`, which admits every joiner of the ballot.

Assumed: one attempt to vote, in which each observer has one vote. Members that leave are not in the model.

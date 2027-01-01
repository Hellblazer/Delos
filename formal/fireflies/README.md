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

# Can the votes of the observers install two views?

The observers of a view vote for the next one, then confirm the votes that they have, and enough confirmations of one ballot install it. If that fails they try again. The rules are in [ADR-0023](../../docs/adr/0023-observers-confirm-the-votes.md). Seven models look at them. Below, t observers may lie, and Q is how many have to say the same.

**Result.** In one view, however many attempts it takes, only one ballot is installed (OneView), and none that no honest observer wants (OnlyWanted). In [ViewAttempts.tla](ViewAttempts.tla) the liar can vote for anything that its messages can prove, and each observer sees any part of the votes, Q at least. One that knows of no change confirms the votes of the others without one of its own, and may vote after that. The observers can always go on to the last attempt of the model (NeverStuck). That does not say that a view is installed: a liar that times its votes well can prevent it, as the ADR says.

[ViewLists.tla](ViewLists.tla) has views that follow each other. Members join, start again with or without their stored votes, and may be told of false views by all that they ask. There is only one view at each place (OneChain), and an honest run says one thing in it (OneWord). That needs three rules: only the run that the view lists counts, a member is silent in a view before the last one it spoke in, and a vote names the height of its view.

[ViewGroups.tla](ViewGroups.tla) has one member, what it has stored, and groups that are formed anew. It says one thing at each point (OneWord) if it is silent in earlier views and in groups that it has left.

[ViewHeal.tla](ViewHeal.tla) has observers that start again without their votes. After the next view change all of them count again (Heals), if a new run is a reason for a view change and if messages name the place of a view, as its id is the same as before.

The other three show what a vote lists after an attempt that has confirmed nothing. A liar cannot have a run listed that does not exist (RealRun, [ListRun.tla](ListRun.tla)), nor keys that are not the observer's (OfTheLog) or that the present view has replaced (NeverBefore, [ListKeys.tla](ListKeys.tla)). If an observer gives each voter another run, all who have the same votes still list the same (Same, [ListAgree.tla](ListAgree.tla)).

| Configuration | Changed | Result |
|---|---|---|
| AttemptsFour | four observers of which one lies, three attempts | OneView, OnlyWanted and NeverStuck hold |
| AttemptsFourCopies | an observer that votes several times is counted each time | OnlyWanted is violated |
| AttemptsLate | | shows a view that is installed in a later attempt |
| AttemptsAfter | | shows an observer that votes after it has confirmed the votes of others |
| ListsOne | one view change, two restarts | OneChain and OneWord hold |
| ListsAnyRun | any run counts | OneChain is violated |
| ListsNoHeight | a member speaks in earlier views too | OneChain is violated |
| ListsLinkBare | a vote does not name the height | OneChain is violated |
| ListsGoesOn, ListsBack | | show a second view change, and a new run that votes |
| Groups | two groups of two heights each | OneWord holds |
| GroupsNoHeight, GroupsNotLeft | not silent in earlier views, or in groups that it has left | OneWord is violated |
| HealOne | one restart | Heals holds |
| HealNoTrigger | a new run is no reason for a view change | Heals is violated |
| HealById | messages name the id of the view | Heals is violated |
| HealDoes | | shows an observer that counts again |
| RunFour, RunSeven | four observers and one liar, or seven and two | RealRun holds |
| RunFourBefore | the run that most name, however few | RealRun is violated |
| AgreeFour | four observers | Same holds |
| AgreeFourOwnOnly | each lists the run that it knows if none has more than t names | Same is violated |
| KeysFourSomeFloor | four observers and one liar | OfTheLog and NeverBefore hold |
| KeysFourSome | nothing is said of the keys that the view lists | NeverBefore is violated |
| KeysFourAny | one name is enough | OfTheLog is violated |

Larger ones were run once and are not part of the build, all without an error: ViewAttempts with four observers and four attempts, with seven, two liars and three attempts, and with ten, three liars and two attempts, in these three with a vote of every observer in the first attempt. ViewLists with two view changes and one restart, from four observers and from one founder. ViewHeal with two restarts. ListAgree and ListKeys with seven observers.

Java at `acaf3517`: Confirm and Allows are `ViewVotes.settle`, with `votes` and `confirmations`, and Installs is `ViewVotes.won`. Picks is `View.finalizeViewChange` with `agreed`. The run that counts is `ViewManagement.mayVote` and `listed`, what is stored is `VoteStore`, and the reason for a view change is `ViewManagement.listsAnew`. The rules of the three list models are `ViewManagement.agreed`.

Assumed: signatures and digests cannot be forged, and what an observer has stored is not replaced by an older copy. The models are apart from each other: ViewLists takes one round of votes for each view, as ViewAttempts shows that the rounds of one view agree. In ViewAttempts an observer whose votes show no ballot that can still win votes for its first one again, where the Java votes for the changes that Q of the votes have in common. ViewHeal has no liar, helps a member that is several views behind, which the Java does for one view only, and has no pause between two view changes for the same observer. The 1000 rounds of that pause are not in any model.

# How late may a live member answer?

A member that is accused has some time to answer. After that the others shun it, and an observer votes for a view without it once no shunning has come for a while. Its answer may still be on the way then. In [ComingBack.tla](ComingBack.tla) one observer hears of a live member that answers late, and of others that die at any time. Its waiting has an end, so that shunnings which go on and on do not put off the vote for ever.

**Result.** The live member is kept (Kept) if its new note comes before the time to answer and Young together are over. Young is the time for which a vote does not leave out one that was given up on. Without that rule the vote can come just after the member was given up on, when all waiting ends at that moment. Then only the time to answer is sure.

| Configuration | Changed | Result |
|---|---|---|
| BackHolds | 5 steps to answer and 2 for Young, note after 6; the member is late three times, two others die | Kept holds |
| BackLarge | 7 steps to answer and 2 for Young, note after 8; three others die | Kept holds |
| BackNoRule | as BackHolds without the rule; late once, three others die | Kept is violated |
| BackLate | the note comes after 7 steps, when the time is over | Kept is violated |
| BackReach | | shows a vote |

With the defaults a step stands for a second. The 5 and 2 steps are `rebuttalTime` and `quietTime`, and 7 steps are the 140 rounds of 50 ms that a member of a group of 100 has to answer. A member that needs longer than both times together can lose its place. The [README of Fireflies](../../fireflies/README.md) says so, and that `rebuttalTime` is to be raised where answers take longer.

Java at `d4bfa95f`: Accuse and Shun are `View.hold`, `notRebut` and `gc`, and Answer is `roundsToAnswer` with `rebuttalTime`. TakenBack is a note for the present view that comes later than the one held. Old is `streamLeaving` with `roundsUntilLeaving`, and Due is `ViewManagement.roundsToWait` with `roundsToSettle`. `ViewAgreementTest` tests the rule in Java, `whoeverWasGivenUpOnAMomentBeforeIsNotLeftOut` among others.

Assumed: Return is known, and it includes the asking and the way of the note to all observers. Not in the model: that observers may differ on who was given up on a moment ago, and then need another attempt; joins; members that are shunned for what they did, which a vote leaves out at once; the longer time of a member that a new view keeps; and rounds that take longer over a slow network.

# Can observers come back after the others have voted against them?

A view needs the votes of 3 of its 4 observers to change. If two stop, the other two vote for a view without them, which cannot succeed, and then the two start again with what they have said. In [LateBack.tla](LateBack.tla) each observer answers for itself whether it takes one back. One that comes back needs the answers of two others.

**Result.** In the end all are in the view or in the next one (NobodyLeft), at most one next view is installed (OneView), and it has enough members to change again (CanGoOn). That takes three rules: an observer takes back whoever the view cannot change without (Rule), it casts no vote of its own for a view that could not change again (Small), and it gives a member that it refuses the time to come back too (Clock).

| Configuration | Changed | Result |
|---|---|---|
| LateFour, LateFive | a view of four and of five members, one attempt | NobodyLeft, OneView and CanGoOn hold |
| LateDeadFour, LateDeadFive | two attempts, and one of the two never comes back | the same hold |
| LateNotNeeded | whoever has voted against a member never takes it back | AtRest is violated |
| LateNoTime | a member that is refused is given no time | AtRest is violated |
| LateSmallView | observers vote for a view of two | CanGoOn is violated |
| LateReach | | shows a member that is back while there is a vote against it |

AtRest is NobodyLeft for the states in which nothing more happens by itself. With two attempts, and both coming back, it was checked once for four and for five members, without an error. NobodyLeft itself was not checked with these, as that takes too long.

Java at `80242cbd`: Needed is `ViewManagement.canChangeWithout`, Answer, Refuse and LetsIn are `View.takesBack` with `hasSaidLeaves`, and RunsOut is `View.notIn`. Lives is `ViewManagement.canChangeAfter`. What is needed to be let in again is `Binding.present`. Out is `View.votedOut`. `LateObserversTest` has groups of four, five and eight members in which this happens.

Assumed: one that gets enough answers does so in time, and one that is voted out joins again, which the Java leaves to the application. Not in the model: joins of others, a lying observer that votes, and more than two restarts.

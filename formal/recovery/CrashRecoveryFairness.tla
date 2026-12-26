------------------------ MODULE CrashRecoveryFairness ------------------------
\* Copyright (c) 2026, Hal Hildebrand.
\* All rights reserved.
\* GNU Affero General Public License
\* For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
\* This file is part of the Delos Distributed Systems Framework.
\*
\* CrashRecovery with one of its two fairness conditions left out, to show that
\* CatchUp needs each. Apart from it, so that CrashRecovery stays as archived.
EXTENDS CrashRecovery
WithoutReturn == Init /\ [][Next]_vars /\ WF_vars(Fetch)
WithoutFetch == Init /\ [][Next]_vars /\ WF_vars(Return)
=============================================================================

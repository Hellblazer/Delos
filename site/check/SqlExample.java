// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the SQL state page, and the results in js/statements.js: each statement on four members of a chain, and
// on four databases of the original H2, which the same statements are sent to one after another.
//   java -cp CLASSPATH_OF_SQL_STATE:h2.jar check/SqlExample.java
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.choam.*;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.membership.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.state.*;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.mem.*;

import java.nio.file.Files;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class SqlExample {
    static final String[][] STATEMENTS = {
        { "insert into results values (1, 100 - 10)", "1" },
        { "insert into results values (2, rand())", "2" },
        { "insert into results values (3, random_uuid())", "3" },
        { "insert into results values (4, current_timestamp)", "4" },
        { "insert into results values (5, memory_used())", "5" },
        { "insert into results select 6, count(*) from system_range(1, 20000000) where mod(x, 7) = 0", "6" } };

    static String read(Connection connection, String id) throws SQLException {
        try (var s = connection.createStatement(); var rs = s.executeQuery("select val from results where id = " + id)) {
            return rs.next() ? rs.getString(1) : "no row";
        }
    }

// page
static CHOAM member(SigningMember member, List<Member> founders,
                    DynamicContext<Member> context, Router router,
                    SqlStateMachine state) {
    var parameters = Parameters.newBuilder()
                               .setFoundWithoutStore(true);
    parameters.setFounding(Founding.of(founders,
        parameters.settings(joins -> List.of()),
        DigestAlgorithm.DEFAULT.digest("example")));
    parameters.getProducer().ethereal().setSigner(member);
    return new CHOAM(parameters.build(
        RuntimeParameters.newBuilder()
            .setMember(member)
            .setContext(context)
            .setCommunications(router)
            .setProcessor(state.getExecutor())
            .setCheckpointer(state.getCheckpointer())
            .setRestorer(state.getBootstrapper())
            .build()));
}
// end

    public static void main(String[] args) throws Exception {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), new SecureRandom());
        var members = IntStream.range(0, 4).mapToObj(i -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier())).toList();
        var name = UUID.randomUUID().toString();
        var routers = new ArrayList<Router>();
        var chains = new ArrayList<CHOAM>();
        var states = new ArrayList<SqlStateMachine>();
        for (var m : members) {
            DynamicContext<Member> context = DynamicContext.newBuilder().setBias(3).setCardinality(4).build();
            members.forEach(context::activate);
            var router = new LocalServer(name, (SigningMember) m).router(ServerConnectionCache.newBuilder().setTarget(8));
            var directory = Files.createTempDirectory("sql-example");
            var number = states.size();
// page
var state = new SqlStateMachine(m.getId(), context.getId(),
    "jdbc:h2:mem:member" + number, new Properties(), directory.toFile());
// end
            routers.add(router);
            states.add(state);
            chains.add(member((SigningMember) m, members, context, router, state));
        }
        routers.forEach(Router::start);
        chains.forEach(CHOAM::start);
        for (int i = 0; i < 300 && !chains.stream().allMatch(CHOAM::active); i++) {
            Thread.sleep(100);
        }
        var choam = chains.getFirst();
        {
            var state = states.getFirst();
// page
var mutator = state.getMutator(choam.getSession());
mutator.execute(Mutator.batch("create table users (id int primary key, name varchar(255))",
                              "insert into users values (1, 'Ada')"),
                Duration.ofSeconds(30)).get();
// end
        }
        Thread.sleep(1500);
        for (var state : states) {
// page
try (var connection = state.newConnection();
     var query = connection.createStatement();
     var users = query.executeQuery("select id, name from users order by id")) {
    while (users.next()) {
        System.out.println(users.getInt(1) + " " + users.getString(2));
    }
}
// end
        }
        var mutator = states.getFirst().getMutator(choam.getSession());
        mutator.execute(Mutator.batch("create table results (id int primary key, val varchar)"), Duration.ofSeconds(30)).get();
        var ordinary = new ArrayList<Connection>();
        for (int i = 0; i < 4; i++) {
            ordinary.add(new org.h2.Driver().connect("jdbc:h2:mem:ordinary" + i, new Properties()));
            ordinary.getLast().createStatement().execute("create table results (id int primary key, val varchar)");
        }
        for (var s : STATEMENTS) {
            System.out.println("== " + s[0]);
            try {
                mutator.execute(Mutator.batch(s[0]), Duration.ofSeconds(30)).get();
            } catch (ExecutionException e) {
                System.out.println("refused: " + e.getCause());
            }
            Thread.sleep(1500);
            for (var m : states) {
                try (var c = m.newConnection()) {
                    System.out.println("delos    " + read(c, s[1]) + "  at block " + m.getCurrentBlock().height());
                }
            }
            for (var c : ordinary) {
                c.createStatement().execute(s[0]);
                System.out.println("ordinary " + read(c, s[1]));
            }
        }
        System.exit(0);
    }
}

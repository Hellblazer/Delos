// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Random groups, folders and grants, and what DirectOracle.check answers for them. check/access.mjs compares js/access.js.
//   java -cp CLASSPATH_OF_DELPHINIUS_WITH_TESTS check/AccessVectors.java > access.txt && node check/access.mjs access.txt
import com.hellblazer.delos.delphinius.*;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

import java.sql.DriverManager;
import java.util.*;

public class AccessVectors {
    public static void main(String[] args) throws Exception {
        var connection = DriverManager.getConnection("jdbc:h2:mem:vectors");
        var database = new H2Database();
        database.setConnection(new JdbcConnection(connection));
        new Liquibase("/delphinius/initialize.xml", new ClassLoaderResourceAccessor(), database).update("");
        var oracle = new DirectOracle(connection);
        var r = new Random(7);
        for (int round = 0; round < 200; round++) {
            var users = Oracle.namespace("u" + round);
            var files = Oracle.namespace("f" + round);
            var edit = files.relation("edit");
            var lines = new ArrayList<String>();
            for (int i = 0; i < 6; i++) { // from a lower number to a higher one, so without cycles
                for (int j = i + 1; j < 6; j++) {
                    if (r.nextInt(4) == 0) {
                        oracle.map(users.subject("" + i), users.subject("" + j)).get();
                        lines.add("s" + i + j);
                    }
                    if (r.nextInt(4) == 0) {
                        oracle.map(files.object("" + i, edit), files.object("" + j, edit)).get();
                        lines.add("o" + i + j);
                    }
                }
            }
            for (int n = r.nextInt(4); n >= 0; n--) {
                int i = r.nextInt(6), j = r.nextInt(6);
                oracle.add(users.subject("" + i).assertion(files.object("" + j, edit))).get();
                lines.add("g" + i + j);
            }
            for (int n = r.nextInt(3); n > 0; n--) { // and some mappings removed
                var maps = lines.stream().filter(l -> l.charAt(0) != 'g').toList();
                if (maps.isEmpty()) {
                    break;
                }
                var l = maps.get(r.nextInt(maps.size()));
                String a = l.substring(1, 2), b = l.substring(2);
                if (l.charAt(0) == 's') {
                    oracle.remove(users.subject(a), users.subject(b)).get();
                } else {
                    oracle.remove(files.object(a, edit), files.object(b, edit)).get();
                }
                lines.remove(l);
            }
            var answers = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 6; j++) {
                    answers.append(oracle.check(users.subject("" + i).assertion(files.object("" + j, edit))) ? 1 : 0);
                }
            }
            System.out.println("V " + answers + " " + String.join(" ", lines));
        }
        System.exit(0);
    }
}

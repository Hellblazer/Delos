// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the Delphinius page. The page shows the parts between "page" and "end".
//   java -cp CLASSPATH_OF_DELPHINIUS_WITH_TESTS check/DelphiniusExample.java
import com.hellblazer.delos.delphinius.*;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

import java.sql.DriverManager;

public class DelphiniusExample {
    public static void main(String[] args) throws Exception {
// page
var connection = DriverManager.getConnection("jdbc:h2:mem:rights");
var database = new H2Database();
database.setConnection(new JdbcConnection(connection));
new Liquibase("/delphinius/initialize.xml",
              new ClassLoaderResourceAccessor(), database).update("");

Oracle oracle = new DirectOracle(connection);
var users = Oracle.namespace("users");
var files = Oracle.namespace("files");
var edit = files.relation("edit");

oracle.map(users.subject("Ada"), users.subject("editors")).get();
oracle.map(files.object("report", edit), files.object("plans", edit)).get();
oracle.add(users.subject("editors").assertion(files.object("plans", edit))).get();

var ada = users.subject("Ada").assertion(files.object("report", edit));
System.out.println(oracle.check(ada)); // true

oracle.remove(users.subject("Ada"), users.subject("editors")).get();
System.out.println(oracle.check(ada)); // false
// end
        System.exit(0);
    }
}

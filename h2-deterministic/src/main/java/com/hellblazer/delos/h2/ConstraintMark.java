/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.h2;

/**
 * Which index a unique or referential constraint uses, whether the index goes when the constraint is dropped, and which
 * constraint of the other table a referential one refers to. H2 picks them when the constraint is added, from what is there
 * then, and its statement for the constraint does not say all of it. So a database that is opened again, or made of a
 * script, could pick others, and a later DROP or ALTER would not do the same there.
 * <p>
 * The database writes this in front of the comment of the constraint, in the statement by which it keeps it and in the one
 * of a script. The names are in a literal, as one identifier has no room for them. In the SQL of a sender it is a comment
 * like any other.
 *
 * @param owner      whether the index goes with the constraint
 * @param index      the name of the index, which is one of the table
 * @param referenced the name of the constraint referred to, empty if there is none
 * @param comment    the comment of the constraint, or null
 * @author hal.hildebrand
 */
public record ConstraintMark(boolean owner, String index, String referenced, String comment) {
    private static final String MARK = "DELOS_CONSTRAINT:";

    /**
     * @return what the text has in it, or null if it has no mark, or if this is the SQL of a sender
     */
    public static ConstraintMark of(String text) {
        if (text == null || !text.startsWith(MARK) || SenderSql.CURRENT.get() != null) {
            return null;
        }
        var parts = text.substring(MARK.length()).split(":", 4);
        var index = Integer.parseInt(parts[1]);
        var referenced = index + Integer.parseInt(parts[2]);
        var rest = parts[3];
        return new ConstraintMark(parts[0].equals("1"), rest.substring(0, index), rest.substring(index, referenced),
                                  rest.length() == referenced ? null : rest.substring(referenced + 1));
    }

    @Override
    public String toString() {
        return MARK + (owner ? 1 : 0) + ':' + index.length() + ':' + referenced.length() + ':' + index + referenced
        + (comment == null ? "" : ':' + comment);
    }
}

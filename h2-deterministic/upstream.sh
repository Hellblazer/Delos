#!/usr/bin/env bash
#
# Copyright (c) 2026, Hal Hildebrand.
# All rights reserved.
# GNU Affero General Public License
# For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
# This file is part of the Delos Distributed Systems Framework.
#
# Compares the copies of H2 classes in this module with H2, and moves them to another version.
#
#   ./upstream.sh diff [path]       what Delos changed: all copies, or those with the text in their path
#   ./upstream.sh stat              added and removed lines of each copy
#   ./upstream.sh merge <version>   puts the changes of Delos on the copies of that version of H2
#   ./upstream.sh review <version>  lines that are new in that version and can differ between members
#
# "merge" changes the working tree only, and lists the files with conflicts. Then set h2.version in the pom of the
# repository, resolve them, and see "Moving to Another Version of H2" in the README.
set -euo pipefail

module=$(cd "$(dirname "$0")" && pwd)
java=$module/src/main/java
cache=$module/target/h2-sources
current=$(sed -n 's:.*<h2.version>\(.*\)</h2.version>.*:\1:p' "$module/../pom.xml")
[ -n "$current" ] || { echo "no h2.version in the pom" >&2; exit 1; }

usage() {
    sed -n 's/^#   \(\.\/up\)/\1/p' "$0" >&2
    exit 2
}

# unpacks the sources of a version once
sources() {
    local dir=$cache/$1
    if [ ! -d "$dir" ]; then
        mkdir -p "$cache" &&
            curl -fsSL -o "$cache/$1.jar" "https://repo1.maven.org/maven2/com/h2database/h2/$1/h2-$1-sources.jar" &&
            rm -rf "$dir.part" &&
            mkdir "$dir.part" &&
            unzip -q "$cache/$1.jar" -d "$dir.part" &&
            mv "$dir.part" "$dir" || { echo "no sources of H2 $1" >&2; return 1; }
    fi
    echo "$dir"
}

# the classes that are copies: those that the version has too
copies() {
    (cd "$java" && find org/h2 -name '*.java' | LC_ALL=C sort) | while read -r file; do
        if [ -f "$1/$file" ]; then echo "$file"; fi
    done
}

case "${1:-}" in
diff)
    base=$(sources "$current")
    copies "$base" | { grep -F -- "${2:-}" || true; } | while read -r file; do
        diff -u --label "h2-$current/$file" --label "delos/$file" "$base/$file" "$java/$file" || true
    done
    ;;
stat)
    base=$(sources "$current")
    copies "$base" | while read -r file; do
        { diff "$base/$file" "$java/$file" || true; } |
            awk -v f="$file" '/^>/ { a++ } /^</ { r++ } END { printf "%5d %5d  %s\n", a, r, f }'
    done | sort -rn
    ;;
merge)
    [ $# -eq 2 ] || usage
    base=$(sources "$current")
    next=$(sources "$2")
    [ -z "$(git -C "$module" status --porcelain -- src/main/java)" ] ||
        { echo "commit or stash the changes in src/main/java first" >&2; exit 1; }
    clean=0
    conflicts=()
    gone=()
    while read -r file; do
        if [ ! -f "$next/$file" ]; then
            gone+=("$file")
            continue
        fi
        status=0
        git merge-file --diff3 -L delos -L "h2-$current" -L "h2-$2" "$java/$file" "$base/$file" "$next/$file" || status=$?
        if [ $status -eq 0 ]; then
            clean=$((clean + 1))
        elif [ $status -lt 128 ]; then
            conflicts+=("$file ($status)")
        else
            echo "could not merge $file" >&2
            exit 1
        fi
    done < <(copies "$base")
    echo "$clean merged without conflict: that says nothing about their meaning"
    echo "${#conflicts[@]} with conflicts:"
    [ ${#conflicts[@]} -eq 0 ] || printf '  %s\n' "${conflicts[@]}"
    if [ ${#gone[@]} -gt 0 ]; then
        echo "not in H2 $2, and left as they are:"
        printf '  %s\n' "${gone[@]}"
    fi
    ;;
review)
    [ $# -eq 2 ] || usage
    base=$(sources "$current")
    next=$(sources "$2")
    diff -r -U0 -x server -x tools -x '*.html' "$base/org/h2" "$next/org/h2" -N |
        awk -v next_dir="$next/" '
            /^\+\+\+ / { file = $2; sub(next_dir, "", file); next }
            /^\+/ && /Random|nanoTime|NanoTime|currentTimeMillis|Instant\.now|identityHashCode|getClass\(\)\.hashCode|new (Linked)?Hash(Map|Set)|ConcurrentHashMap|IdentityHashMap|parallel|Thread|(Locale|TimeZone|Charset)\.(getD|d)efault|systemDefault|Memory\(|availableProcessors|Math\.(sin|cos|tan|exp|log|pow)/ {
                print file ": " substr($0, 2)
            }' || true
    ;;
*)
    usage
    ;;
esac

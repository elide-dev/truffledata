#!/usr/bin/env bash
# Build reproducible licensed publication jars using the selected JDK.
set -euo pipefail
kind=$1 output=$2 jdk=$3 source=$4 classpath=$5
shift 5
if [[ $kind == javadoc ]]; then
  artifact=$1 version=$2 doclet=$3 node=$4
  shift 4
fi
root=$PWD
case $output in /*) ;; *) output=$root/$output ;; esac
case $jdk in /*) ;; *) jdk=$root/$jdk ;; esac
case $source in /*) ;; *) source=$root/$source ;; esac
work=$output.work
mkdir -p "$work/META-INF"
trap 'rm -rf "$work"' EXIT
for license in "$@"; do cp "$license" "$work/META-INF/$(basename "$license")"; done
if [[ $kind == javadoc ]]; then
  mkdir -p "$work/src" "$work/docs"
  (cd "$work/src" && "$jdk/bin/jar" --extract --file "$source")
  # Repair comments in the extracted docs copy only. Myna emits literal '<' in
  # element bounds, and the Truffle DSL includes the receiver in instance links.
  find "$work/src" -path '*/generated/*.java' -exec sed -i.bak \
    '/\/\*\* Element i of /s/0 <= i < /0 \&lt;= i \&lt; /g' {} +
  find "$work/src" \( -name 'AbstractRowGen.java' -o -name 'TruffleRowGen.java' \) -exec sed -i.bak \
    's/\(AbstractRow\|TruffleRow\), long, DataLibrary)}/long, DataLibrary)}/g' {} +
  find "$work/src" -name '*.java' -type f | LC_ALL=C sort > "$work/sources"
  "$jdk/bin/javadoc" -quiet --source 25 -classpath "$classpath" \
    -doclet dev.elide.doclet.ElideDoclet -docletpath "$doclet" --js-runtime "$node" \
    --module-name "$artifact" --module-version "$version" --theme elide --signature-formatter none \
    -d "$work/docs" @"$work/sources"
  cp -R "$work/META-INF" "$work/docs/"
  "$jdk/bin/jar" --create --file "$output" --date=1980-01-01T00:00:02Z -C "$work/docs" .
else
  cp "$source" "$output"
  "$jdk/bin/jar" --update --file "$output" --date=1980-01-01T00:00:02Z -C "$work" META-INF
fi
